package com.shelfpulse.ai.modeldownload

import android.content.Context
import android.os.Build
import com.shelfpulse.ai.BuildConfig
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Catalog receipt journal and explicit-check controller. Does not activate
 * models, accept renderer paths, or export an arbitrary pair opener.
 *
 * A catalog offer is fetched and cryptographically admitted afresh on each
 * explicit check; the journal, not the network caller, decides monotonic
 * receipt admission. No key = no storage/network. Persisted digest does
 * not impersonate a signature or recreate an offer after process restart.
 *
 * Separate capped append-only journal; no replacement or auto reset.
 * Every completed pair operation must have a durably recorded IN_FLIGHT
 * first. Any crash/unknown result retains it; only a completely settled
 * successful byte preparation may append PREPARED (not engine-ready).
 */
internal object ModelDownloadJournal {
    private const val ROOT = "download_catalog_journal_v1"
    private const val LOCK = ".catalog-journal.lock"
    private const val MAX_ROWS = 64
    private const val MAX_ROW_BYTES = 1024
    private val zero = "0".repeat(64)
    private val sha = Regex("[0-9a-f]{64}")
    private val versionPattern = Regex("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}")
    private val namePattern = Regex("[0-9]{4}\\.record")

    enum class Kind { AVAILABLE, EMPTY, INCOMPATIBLE, IN_FLIGHT, PREPARED }
    enum class Status { AVAILABLE, NO_MODEL, INCOMPATIBLE, PREPARED_RECEIPT_REVIEW, BLOCKED_VERSION, RETAINED_PAIR_REVIEW, CLEANUP_PENDING }
    class Rejected : IllegalStateException("Model catalog journal rejected")
    class Pending : IllegalStateException("Model catalog journal settlement unconfirmed")

    private data class Candidate(val kind: Kind, val receipt: ModelCatalogContract.Receipt,
        val version: String = "-", val fingerprint: String = "-")

    private data class Row(val sequence: Int, val predecessor: String, val candidate: Candidate) {
        fun bytes(): ByteArray =
            ("SHELFPULSE_CATALOG_JOURNAL_V1\n" + sequence + "\n" + predecessor + "\n" +
                candidate.kind.name + "\n" + candidate.receipt.revision + "\n" +
                candidate.receipt.catalogSha256 + "\n" + candidate.version + "\n" +
                candidate.fingerprint + "\n").toByteArray(Charsets.US_ASCII)
        fun digest() = ModelCatalogContract.digest(bytes())
    }

    private class Scope(val name: String, val sync: (Path) -> Unit) {
        val busy = AtomicBoolean(false)
        val uncertain = AtomicBoolean(false)
    }
    private val production = Scope(ROOT, ::forceDirectory)

    private fun validDigest(value: String) = sha.matches(value) && value != zero
    private fun valid(candidate: Candidate) {
        require(ModelCatalogContract.revision(candidate.receipt, null) == ModelCatalogContract.Revision.NEW)
        if (candidate.kind in setOf(Kind.AVAILABLE, Kind.IN_FLIGHT, Kind.PREPARED)) {
            require(versionPattern.matches(candidate.version) && validDigest(candidate.fingerprint))
        } else require(candidate.version == "-" && candidate.fingerprint == "-")
    }
    private fun fingerprint(d: ModelCatalogContract.ModelDescriptor): String =
        ModelCatalogContract.digest(listOf(ModelCatalogContract.MODEL_ID,
            ModelCatalogContract.FORMAT, ModelCatalogContract.ENGINE, ModelCatalogContract.ABI,
            d.version, d.minAppVersionCode.toString(), d.paramSize.toString(), d.paramSha256,
            d.binSize.toString(), d.binSha256, d.rightsEvidenceSha256, d.qualificationEvidenceSha256)
            .joinToString("\n", postfix = "\n").toByteArray(Charsets.US_ASCII))

    private fun available(offer: VerifiedModelOffer): Candidate =
        Candidate(Kind.AVAILABLE, offer.receipt, offer.descriptor.version, fingerprint(offer.descriptor))

    private fun parse(raw: ByteArray): Row {
        require(raw.size in 1..MAX_ROW_BYTES && raw.all {
            (it.toInt() and 255) in 0x20..0x7e || it == 10.toByte()
        })
        val lines = raw.toString(Charsets.US_ASCII).split('\n')
        require(lines.size == 9 && lines[0] == "SHELFPULSE_CATALOG_JOURNAL_V1" && lines[8].isEmpty())
        val seq = lines[1].toInt()
        val predecessor = lines[2]
        require(seq in 1..MAX_ROWS && sha.matches(predecessor))
        val candidate = Candidate(Kind.valueOf(lines[3]),
            ModelCatalogContract.Receipt(lines[4].toLong(), lines[5]), lines[6], lines[7])
        valid(candidate)
        val row = Row(seq, predecessor, candidate)
        require(row.bytes().contentEquals(raw))
        return row
    }

    private fun compareVersion(a: String, b: String): Int {
        val left = a.split('.').map { it.toInt() }
        val right = b.split('.').map { it.toInt() }
        for (i in 0..2) if (left[i] != right[i]) return left[i].compareTo(right[i])
        return 0
    }
    private fun versionAllowed(rows: List<Row>, candidate: Candidate): Boolean {
        val prepared = rows.lastOrNull { it.candidate.kind == Kind.PREPARED }?.candidate ?: return true
        val order = compareVersion(candidate.version, prepared.version)
        return order > 0
    }
    private fun validateNext(rows: List<Row>, next: Row) {
        require(next.sequence == rows.size + 1 && next.predecessor == (rows.lastOrNull()?.digest() ?: zero))
        val candidate = next.candidate
        valid(candidate)
        val last = rows.lastOrNull()?.candidate
        when (candidate.kind) {
            Kind.IN_FLIGHT -> require(last != null && last.kind == Kind.AVAILABLE &&
                candidate.copy(kind = Kind.AVAILABLE) == last && versionAllowed(rows, last))
            Kind.PREPARED -> require(last != null && last.kind == Kind.IN_FLIGHT &&
                candidate.copy(kind = Kind.IN_FLIGHT) == last)
            else -> {
                require(last?.kind != Kind.IN_FLIGHT)
                when (ModelCatalogContract.revision(candidate.receipt, last?.receipt)) {
                    ModelCatalogContract.Revision.NEW -> Unit
                    ModelCatalogContract.Revision.EXACT_CURRENT -> {
                        // Same exact signed bytes can become compatible or
                        // incompatible after app upgrade/device change. Empty
                        // cannot mutate into a model at the same digest.
                        require(last != null &&
                            ((last.kind == Kind.INCOMPATIBLE && candidate.kind == Kind.AVAILABLE) ||
                            (last.kind in setOf(Kind.AVAILABLE, Kind.PREPARED) && candidate.kind == Kind.INCOMPATIBLE)))
                    }
                    ModelCatalogContract.Revision.REJECTED -> throw Rejected()
                }
            }
        }
    }

    private fun attrs(path: Path) =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    private fun directoryKey(path: Path): Any {
        val a = attrs(path)
        require(a.isDirectory && path.toRealPath() == path)
        return requireNotNull(a.fileKey())
    }
    private fun fileKey(path: Path): Any {
        val a = attrs(path)
        require(a.isRegularFile && path.toRealPath() == path)
        require((Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as? Number)?.toLong() == 1L)
        return requireNotNull(a.fileKey())
    }
    private fun forceDirectory(path: Path) {
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
    }
    private fun filename(sequence: Int) = String.format(Locale.ROOT, "%04d.record", sequence)
    private fun list(root: Path): Set<String> {
        val names = mutableSetOf<String>()
        Files.newDirectoryStream(root).use { entries ->
            for (path in entries) {
                require(names.size < MAX_ROWS + 1)
                val name = path.fileName.toString()
                require(name == LOCK || namePattern.matches(name))
                require(names.add(name))
                fileKey(path)
            }
        }
        return names
    }
    private fun readRow(path: Path): Row {
        val key = fileKey(path)
        val size = attrs(path).size()
        require(size in 1..MAX_ROW_BYTES.toLong())
        val out = ByteArrayOutputStream(size.toInt())
        Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(256)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                require(count in 1..buffer.size && out.size() + count <= MAX_ROW_BYTES)
                out.write(buffer, 0, count)
            }
        }
        require(out.size().toLong() == size && fileKey(path) == key && attrs(path).size() == size)
        return parse(out.toByteArray())
    }

    private class Journal(private val base: Path, private val scope: Scope) {
        private fun <T> transaction(body: (Path, List<Row>) -> T): T {
            if (scope.uncertain.get()) throw Pending()
            if (!scope.busy.compareAndSet(false, true)) throw Pending()
            try {
                if (scope.uncertain.get()) throw Pending()
                val canonical = base.toAbsolutePath().normalize()
                directoryKey(canonical)
                val root = canonical.resolve(scope.name)
                if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.createDirectory(root)
                        scope.sync(canonical)
                    } catch (failure: Exception) {
                        scope.uncertain.set(true)
                        throw Pending()
                    }
                }
                val rootKey = directoryKey(root)
                val lockPath = root.resolve(LOCK)
                val names = list(root)
                if (LOCK !in names) {
                    require(names.isEmpty())
                    try {
                        FileChannel.open(lockPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS).use { channel -> channel.force(true) }
                        scope.sync(root)
                    } catch (failure: Exception) {
                        scope.uncertain.set(true)
                        throw Pending()
                    }
                }
                val lockKey = fileKey(lockPath)
                require(attrs(lockPath).size() == 0L)
                val channel = FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                try {
                    val lock = channel.tryLock() ?: throw Pending()
                    try {
                        require(directoryKey(root) == rootKey && fileKey(lockPath) == lockKey)
                        val rows = readAll(root)
                        // If crash left a complete last record visible but
                        // its force was not confirmed, re-force it and both
                        // directory levels before using it. Earlier linked
                        // records had to settle before the next CREATE_NEW.
                        try {
                            rows.lastOrNull()?.let { last ->
                                val path = root.resolve(filename(last.sequence))
                                val key = fileKey(path)
                                FileChannel.open(path, StandardOpenOption.WRITE,
                                    LinkOption.NOFOLLOW_LINKS).use { file ->
                                    require(fileKey(path) == key)
                                    file.force(true)
                                }
                                require(fileKey(path) == key && readRow(path) == last)
                            }
                            scope.sync(root)
                            scope.sync(canonical)
                        } catch (_: Exception) {
                            scope.uncertain.set(true)
                            throw Pending()
                        }
                        require(directoryKey(root) == rootKey && fileKey(lockPath) == lockKey &&
                            readAll(root) == rows)
                        return body(root, rows)
                    } finally {
                        try { lock.release() } catch (_: Exception) {
                            scope.uncertain.set(true)
                            throw Pending()
                        }
                    }
                } finally {
                    try { channel.close() } catch (_: Exception) {
                        scope.uncertain.set(true)
                        throw Pending()
                    }
                }
            } catch (pending: Pending) { throw pending }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                // Unknown/torn/extraneous state is not reset or repaired.
                throw Rejected()
            } finally { scope.busy.set(false) }
        }

        private fun readAll(root: Path): List<Row> {
            val names = list(root)
            require(LOCK in names)
            val rows = mutableListOf<Row>()
            for (i in 1 until names.size) {
                require(filename(i) in names)
                val row = readRow(root.resolve(filename(i)))
                validateNext(rows, row)
                rows.add(row)
            }
            require(list(root) == names)
            return rows.toList()
        }

        private fun append(root: Path, rows: List<Row>, candidate: Candidate): Row {
            require(rows.size < MAX_ROWS)
            val next = Row(rows.size + 1, rows.lastOrNull()?.digest() ?: zero, candidate)
            validateNext(rows, next)
            val bytes = next.bytes()
            require(bytes.size in 1..MAX_ROW_BYTES)
            val path = root.resolve(filename(next.sequence))
            try {
                val key = directoryKey(root)
                require(readAll(root) == rows && Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
                FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS).use { output ->
                    val created = fileKey(path)
                    val incoming = ByteBuffer.wrap(bytes)
                    while (incoming.hasRemaining()) require(output.write(incoming) > 0)
                    output.force(true)
                    require(fileKey(path) == created)
                }
                scope.sync(root)
                require(directoryKey(root) == key && readAll(root) == rows + next)
                return next
            } catch (_: Exception) {
                scope.uncertain.set(true)
                throw Pending()
            }
        }

        fun requireIdle() = transaction { _, rows ->
            if (rows.lastOrNull()?.candidate?.kind == Kind.IN_FLIGHT) throw Pending()
            require(rows.size < MAX_ROWS)
        }
        fun observe(candidate: Candidate): Pair<Status, Row?> = transaction { root, rows ->
            valid(candidate)
            require(candidate.kind in setOf(Kind.AVAILABLE, Kind.EMPTY, Kind.INCOMPATIBLE))
            val last = rows.lastOrNull()
            if (last?.candidate?.kind == Kind.IN_FLIGHT) throw Pending()
            val row = when {
                last != null && last.candidate == candidate -> last
                last != null && last.candidate.kind == Kind.PREPARED &&
                    candidate.copy(kind = Kind.PREPARED) == last.candidate -> last
                else -> append(root, rows, candidate)
            }
            val status = when (row.candidate.kind) {
                Kind.EMPTY -> Status.NO_MODEL
                Kind.INCOMPATIBLE -> Status.INCOMPATIBLE
                // Historical journal entry alone is not current byte proof or active readiness.
                // A future consumer must reprove the retained exact pair first.
                Kind.PREPARED -> Status.PREPARED_RECEIPT_REVIEW
                Kind.AVAILABLE -> {
                    val prepared = rows.lastOrNull { it.candidate.kind == Kind.PREPARED }?.candidate
                    if (prepared != null && candidate.version == prepared.version &&
                        candidate.fingerprint == prepared.fingerprint) Status.RETAINED_PAIR_REVIEW
                    else if (!versionAllowed(rows, candidate)) Status.BLOCKED_VERSION else Status.AVAILABLE
                }
                Kind.IN_FLIGHT -> throw Pending()
            }
            status to (if (status == Status.AVAILABLE) row else null)
        }

        // Called only after a fresh explicit selection against exact row.
        // The lock is not held during the external pair work. Another
        // process sees durable IN_FLIGHT and cannot begin/observe new work.
        // No generic exception implies safe settlement; preserve IN_FLIGHT.
        fun <T> runPrepared(expected: Row, work: () -> T): T {
            val inflight = transaction { root, rows ->
                if (rows.lastOrNull()?.candidate?.kind == Kind.IN_FLIGHT) throw Pending()
                require(rows.lastOrNull() == expected && expected.candidate.kind == Kind.AVAILABLE &&
                    versionAllowed(rows, expected.candidate))
                // Reserve both records BEFORE invocation; capacity cannot
                // be exhausted merely by opening a pair operation.
                require(rows.size <= MAX_ROWS - 2)
                append(root, rows, expected.candidate.copy(kind = Kind.IN_FLIGHT))
            }
            val result = work()
            transaction { root, rows ->
                require(rows.lastOrNull() == inflight)
                append(root, rows, inflight.candidate.copy(kind = Kind.PREPARED))
            }
            return result
        }
    }

    sealed interface CheckResult {
        data object NotDownloadableProfile : CheckResult
        data object NoTrustedKey : CheckResult
        data object WifiRequired : CheckResult
        data object NoPublishedCatalog : CheckResult
        data object Unavailable : CheckResult
        data object CleanupPending : CheckResult
        data class Catalog(val status: Status) : CheckResult
    }

    /**
     * Explicit user check entry only, no startup/background callsite. The
     * actual signed-catalog client is the only authority; no public method
     * accepts caller-minted Admission.Empty/Incompatible or raw candidates.
     * No key is currently configured and therefore this cannot fetch.
     *
     * Pair dispatch intentionally not exposed until the exact transport's
     * owned pair session, full drain and pair-store reproof are integrated.
     */
    internal class Controller(context: Context) {
        private val app = context.applicationContext
        private var selected: Pair<VerifiedModelOffer, Row>? = null
        private val checking = AtomicBoolean(false)

        suspend fun checkExplicit(): CheckResult {
            if (!BuildConfig.DOWNLOADABLE_ENGINE) return CheckResult.NotDownloadableProfile
            if (!ModelCatalogContract.trustConfigured()) return CheckResult.NoTrustedKey
            if (!checking.compareAndSet(false, true)) return CheckResult.CleanupPending
            selected = null
            try {
                val journal = Journal(app.filesDir.toPath(), production)
                withContext(Dispatchers.IO) { journal.requireIdle() }
                // Fresh signature verification, then serialized monotonic
                // observation against the actual durable journal. No offer
                // is reconstructed from an untrusted persisted descriptor.
                val abi = if (ModelCatalogContract.ABI in Build.SUPPORTED_ABIS) ModelCatalogContract.ABI else ""
                return when (val response = ModelCatalogClient(app).check(null, BuildConfig.VERSION_CODE.toLong(), abi)) {
                    ModelCatalogClient.CheckResult.NoTrustedKey -> CheckResult.NoTrustedKey
                    ModelCatalogClient.CheckResult.WifiRequired -> CheckResult.WifiRequired
                    ModelCatalogClient.CheckResult.CleanupPending -> CheckResult.CleanupPending
                    ModelCatalogClient.CheckResult.NoPublishedCatalog -> CheckResult.NoPublishedCatalog
                    ModelCatalogClient.CheckResult.Unavailable -> CheckResult.Unavailable
                    is ModelCatalogClient.CheckResult.Admission -> {
                        val admission = response.admission
                        val candidate = when (admission) {
                            is VerifiedModelOffer.Admission.Available -> available(admission.offer)
                            is VerifiedModelOffer.Admission.Empty -> Candidate(Kind.EMPTY, admission.receipt)
                            is VerifiedModelOffer.Admission.Incompatible -> Candidate(Kind.INCOMPATIBLE, admission.receipt)
                            else -> return CheckResult.Unavailable
                        }
                        val (status, row) = withContext(Dispatchers.IO) { journal.observe(candidate) }
                        if (row != null && admission is VerifiedModelOffer.Admission.Available)
                            selected = admission.offer to row
                        CheckResult.Catalog(status)
                    }
                }
            } catch (cancel: CancellationException) {
                selected = null
                throw cancel
            } catch (_: Pending) {
                selected = null
                return CheckResult.CleanupPending
            } catch (_: Exception) {
                selected = null
                return CheckResult.Unavailable
            } finally { checking.set(false) }
        }
    }

    /** Synthetic transaction fixture, never production authority or root. */
    internal class SyntheticFixture(base: Path, syncProbe: () -> Unit = {}) {
        private val journal = Journal(base, Scope("fixture_catalog_journal_v1") { path ->
            syncProbe()
            forceDirectory(path)
        })
        private var selected: Row? = null
        fun observe(kind: Kind, receipt: ModelCatalogContract.Receipt,
            version: String = "-", fingerprint: String = "-"): Status {
            selected = null
            val (status, row) = journal.observe(Candidate(kind, receipt, version, fingerprint))
            selected = row
            return status
        }
        private fun pairCandidate(spec: DownloadedPairStore.SyntheticSpec): Candidate =
            Candidate(Kind.AVAILABLE, spec.receipt, spec.modelVersion,
                fingerprint(ModelCatalogContract.ModelDescriptor(spec.modelVersion, 1L, spec.paramSize,
                    spec.paramSha256, spec.binSize, spec.binSha256, spec.rightsEvidenceSha256,
                    spec.qualificationEvidenceSha256)))
        fun observePair(spec: DownloadedPairStore.SyntheticSpec): Status {
            val candidate = pairCandidate(spec)
            return observe(candidate.kind, candidate.receipt, candidate.version, candidate.fingerprint)
        }
        fun preparePairExplicit(pairStore: DownloadedPairStore.SyntheticFixture, base: Path,
            spec: DownloadedPairStore.SyntheticSpec, check: () -> Unit,
            openParam: () -> java.io.InputStream, openBin: () -> java.io.InputStream): DownloadedPairStore.SyntheticPrepared {
            val exact = selected ?: throw Rejected()
            selected = null
            if (exact.candidate != pairCandidate(spec)) throw Rejected()
            return journal.runPrepared(exact) { pairStore.prepare(base, spec, check, openParam, openBin) }
        }
        fun idle() = journal.requireIdle()
        fun <T> downloadExplicit(work: () -> T): T {
            val exact = selected ?: throw Rejected()
            selected = null
            return journal.runPrepared(exact, work)
        }
    }
}
