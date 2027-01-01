package com.shelfpulse.ai.modeldownload

import android.app.Application
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.BuildConfig
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import org.junit.Test
import org.junit.runner.RunWith

// One fixed filesystem-only API31 test, not a model or native engine test.
// All files are synthetic, in a new private cache child of the isolated
// package. Leave the child for disposable emulator teardown, never sweep.
@RunWith(AndroidJUnit4::class)
class DownloadedPairFilesystemDeviceFixtureTest {
    private fun need(ok: Boolean) { check(ok) }
    private fun key(path: Path, directory: Boolean): Any {
        val a = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        need(if (directory) a.isDirectory else a.isRegularFile)
        need(path.toRealPath() == path)
        return requireNotNull(a.fileKey())
    }
    private fun links(path: Path): Long =
        (Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as? Number)?.toLong()
            ?: error("Link metadata unavailable")
    private fun absent(path: Path) = Files.notExists(path, LinkOption.NOFOLLOW_LINKS)
    private fun force(path: Path) {
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
    }
    private fun marker(s: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("shelfpulse_pair_fs", s)
        })
    }

    @Test fun actualApi31MetadataAndSyntheticPairNoReplacement() {
        var phase = "admission"
        try {
            val inst = InstrumentationRegistry.getInstrumentation()
            val context = inst.targetContext
            need(Build.VERSION.SDK_INT == 31 && context.packageName == "com.shelfpulse.ai.pairfixture")
            need(context.applicationContext.javaClass == Application::class.java)
            need(BuildConfig.MODEL_FREE && !BuildConfig.DOWNLOADABLE_ENGINE)
            need(absent(context.filesDir.toPath().resolve("downloaded_ncnn_v1")))
            val base = context.cacheDir.toPath().toRealPath().resolve("pair-filesystem-fixture")
            Files.createDirectory(base)
            marker("api31_isolated_plain_application")

            phase = "filekey_nlink"
            val baseKey = key(base,true)
            val first = Files.write(base.resolve("probe-original"), byteArrayOf(4,5), StandardOpenOption.CREATE_NEW)
            val firstKey = key(first,false)
            need(links(first) == 1L)
            val hard = Files.createLink(base.resolve("probe-hard"), first)
            need(key(hard,false) == firstKey && links(first) == 2L && links(hard) == 2L)
            need(Files.readAllBytes(first).contentEquals(byteArrayOf(4,5)))
            marker("api31_filekey_and_single_multilink")

            phase = "directory_force"
            force(base)
            need(key(base,true) == baseKey)
            marker("api31_directory_force")

            phase = "same_parent_no_replacement"
            val source = Files.createDirectory(base.resolve("probe-source"))
            val occupied = Files.createDirectory(base.resolve("probe-occupied"))
            val sourceKey = key(source,true)
            val occupiedKey = key(occupied,true)
            val leaf = Files.write(source.resolve("leaf"), byteArrayOf(6), StandardOpenOption.CREATE_NEW)
            val leafKey = key(leaf,false)
            var refused = false
            try { Files.move(source, occupied) } catch (_: IOException) { refused = true }
            need(refused && key(source,true) == sourceKey && key(occupied,true) == occupiedKey)
            need(key(leaf,false) == leafKey && Files.readAllBytes(leaf).contentEquals(byteArrayOf(6)))
            Files.newDirectoryStream(occupied).use { need(!it.iterator().hasNext()) }
            val final = base.resolve("probe-moved")
            Files.move(source, final)
            force(base)
            need(absent(source) && key(final,true) == sourceKey && key(final.resolve("leaf"),false) == leafKey)
            marker("api31_same_parent_no_replacement")

            phase = "synthetic_pair"
            val legacy = Files.write(base.resolve("legacy-sentinel"), byteArrayOf(9), StandardOpenOption.CREATE_NEW)
            val legacyKey = key(legacy,false)
            val param = "7767517\n1 1\nInput data 0 1 in\n".toByteArray()
            val bin = byteArrayOf(1,2,3,4)
            val spec = DownloadedPairStore.SyntheticSpec("1.0.0", ModelCatalogContract.Receipt(1,"a".repeat(64)),
                param.size.toLong(), ModelCatalogContract.digest(param), bin.size.toLong(),
                ModelCatalogContract.digest(bin), "b".repeat(64), "c".repeat(64))
            val fixture = DownloadedPairStore.SyntheticFixture()
            var opens = 0
            val prepared = fixture.prepare(base,spec,{}, { opens++; ByteArrayInputStream(param) },
                { opens++; ByteArrayInputStream(bin) })
            val root = base.resolve("fixture_downloaded_ncnn_v1")
            val pair = root.resolve("pair-${spec.paramSha256}-${spec.binSha256}")
            need(opens == 2 && prepared.param.parent == pair && prepared.bin.parent == pair && prepared.receipt.parent == pair)
            need(absent(root.resolve("pending")) && key(root,true) != baseKey)
            val paramKey = key(prepared.param,false)
            val binKey = key(prepared.bin,false)
            val receiptKey = key(prepared.receipt,false)
            need(listOf(prepared.param,prepared.bin,prepared.receipt).all { links(it) == 1L })
            need(Files.readAllBytes(prepared.param).contentEquals(param) && Files.readAllBytes(prepared.bin).contentEquals(bin))
            val receipt = Files.readAllBytes(prepared.receipt)
            need(receipt.size in 1..1024)
            marker("api31_exact_synthetic_pair_promoted")

            phase = "reuse_conflict"
            val reused = fixture.prepare(base,spec,{}, { error("Reuse reopened param") }, { error("Reuse reopened bin") })
            need(reused == prepared)
            var denied = false
            var conflictOpens = 0
            try {
                fixture.prepare(base,spec.copy(receipt = ModelCatalogContract.Receipt(2,"d".repeat(64))),{},
                    { conflictOpens++; ByteArrayInputStream(param) }, { conflictOpens++; ByteArrayInputStream(bin) })
            } catch (_: DownloadedPairStore.Rejected) { denied = true }
            need(denied && conflictOpens == 0 && key(prepared.param,false) == paramKey && key(prepared.bin,false) == binKey &&
                key(prepared.receipt,false) == receiptKey && Files.readAllBytes(prepared.receipt).contentEquals(receipt))
            need(Files.readAllBytes(prepared.param).contentEquals(param) && Files.readAllBytes(prepared.bin).contentEquals(bin))
            need(key(legacy,false) == legacyKey && Files.readAllBytes(legacy).contentEquals(byteArrayOf(9)))
            need(absent(root.resolve("pending")) && absent(base.resolve("downloaded_ncnn_v1")) &&
                absent(context.filesDir.toPath().resolve("downloaded_ncnn_v1")))
            marker("api31_exact_reuse_conflict_legacy_preserved")
            marker("api31_fixture_pass_retained_no_activation")
        } catch (_: Exception) {
            marker("hold_$phase")
            throw AssertionError("ShelfPulse API31 filesystem fixture HOLD: $phase")
        }
    }

    // Diagnostic lane only. Record every independent primitive on the same
    // new disposable private files, including precise blocked prerequisites.
    // Any original predicate (or candidate Os predicate) that fails is HOLD.
    // Never invoke the pair/journal store or select a production fallback.
    @Test fun actualApi31MetadataPrimitiveDiagnostics() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        need(Build.VERSION.SDK_INT == 31 && context.packageName == "com.shelfpulse.ai.pairfixture")
        need(context.applicationContext.javaClass == Application::class.java)
        need(BuildConfig.MODEL_FREE && !BuildConfig.DOWNLOADABLE_ENGINE)
        need(absent(context.filesDir.toPath().resolve("downloaded_ncnn_v1")))
        val parent = context.cacheDir.toPath().toRealPath()
        val base = Files.createDirectory(parent.resolve("pair-metadata-diagnostic"))
        marker("diag_admission_pass")
        var all = true
        fun probe(name: String, prerequisite: Boolean = true, block: () -> Unit): Boolean {
            if (!prerequisite) {
                all = false
                marker("diag_${name}_blocked")
                return false
            }
            val ok = try { block(); true } catch (_: Exception) { false }
            if (!ok) all = false
            marker("diag_${name}_${if (ok) "pass" else "hold"}")
            return ok
        }
        fun same(a: StructStat, b: StructStat) =
            a.st_dev == b.st_dev && a.st_ino == b.st_ino
        fun basic(path: Path) =
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val dirCanonical = probe("dir_canonical") { need(base.toRealPath() == base) }
        var dirAttrs: BasicFileAttributes? = null
        val dirBasic = probe("jdk_dir_basic", dirCanonical) {
            dirAttrs = basic(base)
            need(requireNotNull(dirAttrs).isDirectory)
        }
        probe("jdk_dir_key", dirBasic) {
            val firstKey = requireNotNull(requireNotNull(dirAttrs).fileKey())
            need(firstKey == requireNotNull(basic(base).fileKey()))
        }
        var dirStat: StructStat? = null
        val osDir = probe("os_dir_stat", dirCanonical) {
            dirStat = Os.lstat(base.toString())
            val a = requireNotNull(dirStat)
            need(OsConstants.S_ISDIR(a.st_mode) && a.st_ino != 0L && a.st_nlink > 0L)
            need(same(a, Os.lstat(base.toString())))
        }
        val first = base.resolve("probe-original")
        val bytes = byteArrayOf(4,5)
        val created = probe("file_create", dirCanonical && osDir) {
            need(absent(first))
            need(same(requireNotNull(dirStat), Os.lstat(base.toString())))
            Files.write(first, bytes, StandardOpenOption.CREATE_NEW)
        }
        val fileCanonical = probe("file_canonical", created) { need(first.toRealPath() == first) }
        var fileAttrs: BasicFileAttributes? = null
        val fileBasic = probe("jdk_file_basic", fileCanonical) {
            fileAttrs = basic(first)
            need(requireNotNull(fileAttrs).isRegularFile)
        }
        val fileKey = probe("jdk_file_key", fileBasic) {
            val a = requireNotNull(requireNotNull(fileAttrs).fileKey())
            need(a == requireNotNull(basic(first).fileKey()))
        }
        probe("jdk_file_nlink_one", fileCanonical) { need(links(first) == 1L) }
        var fileStat: StructStat? = null
        val osFile = probe("os_file_stat", fileCanonical) {
            fileStat = Os.lstat(first.toString())
            val a = requireNotNull(fileStat)
            need(OsConstants.S_ISREG(a.st_mode) && a.st_ino != 0L)
            need(a.st_dev == requireNotNull(dirStat).st_dev)
            need(same(a, Os.lstat(first.toString())))
        }
        val osSingle = probe("os_file_nlink_one", osFile) {
            need(requireNotNull(fileStat).st_nlink == 1L)
            need(Os.lstat(first.toString()).st_nlink == 1L)
        }
        val hard = base.resolve("probe-hard")
        // JDK hardlink operation only on the fresh owned synthetic file. A
        // failed JDK metadata probe does not authorize any production use.
        val linked = probe("jdk_hard_create", fileCanonical && osSingle && osDir) {
            need(absent(hard) && base.toRealPath() == base && first.toRealPath() == first)
            val d = Os.lstat(base.toString())
            val a = Os.lstat(first.toString())
            need(OsConstants.S_ISDIR(d.st_mode) && same(requireNotNull(dirStat), d))
            need(OsConstants.S_ISREG(a.st_mode) && same(requireNotNull(fileStat), a) && a.st_nlink == 1L)
            need(Files.readAllBytes(first).contentEquals(bytes))
            Files.createLink(hard, first)
        }
        val hardCanonical = probe("hard_canonical", linked) { need(hard.toRealPath() == hard) }
        var hardAttrs: BasicFileAttributes? = null
        val hardBasic = probe("jdk_hard_basic", hardCanonical) {
            hardAttrs = basic(hard)
            need(requireNotNull(hardAttrs).isRegularFile)
        }
        probe("jdk_hard_key_shared", hardBasic && fileKey) {
            val a = requireNotNull(requireNotNull(fileAttrs).fileKey())
            need(a == requireNotNull(requireNotNull(hardAttrs).fileKey()) &&
                a == requireNotNull(basic(first).fileKey()))
        }
        probe("jdk_hard_nlink_two", hardCanonical) { need(links(first) == 2L && links(hard) == 2L) }
        var hardStat: StructStat? = null
        val osHard = probe("os_hard_stat_shared", hardCanonical && osFile) {
            hardStat = Os.lstat(hard.toString())
            val a = requireNotNull(hardStat)
            val original = Os.lstat(first.toString())
            need(OsConstants.S_ISREG(a.st_mode) && OsConstants.S_ISREG(original.st_mode))
            need(same(requireNotNull(fileStat), original) && same(original, a))
        }
        probe("os_hard_nlink_two", osHard) {
            need(requireNotNull(hardStat).st_nlink == 2L && Os.lstat(first.toString()).st_nlink == 2L)
        }
        probe("original_bytes", fileCanonical) { need(Files.readAllBytes(first).contentEquals(bytes)) }
        probe("hard_bytes", hardCanonical) { need(Files.readAllBytes(hard).contentEquals(bytes)) }
        probe("retained_dir_identity", osDir) {
            need(base.toRealPath() == base && same(requireNotNull(dirStat), Os.lstat(base.toString())))
            need(absent(context.filesDir.toPath().resolve("downloaded_ncnn_v1")))
            need(absent(base.resolve("fixture_downloaded_ncnn_v1")))
        }
        marker(if (all) "diag_all_predicates_pass_no_activation" else "diag_hold_no_activation")
        if (!all) throw AssertionError("ShelfPulse API31 metadata diagnostic HOLD")
    }

    // Ordinary single-link storage and the adversarial hardlink negative are
    // separate evidence. A platform that refuses link creation must not make
    // ordinary valid files look unsupported, nor silently pass the negative.
    @Test fun actualApi31OrdinaryPairAndHardlinkBoundary() {
        var phase = "admission"
        fun boundary(s: String) = marker("boundary_$s")
        fun statSame(a: StructStat, b: StructStat) =
            a.st_dev == b.st_dev && a.st_ino == b.st_ino
        fun jdkCategory(e: Exception): String = when (e) {
            is java.nio.file.AccessDeniedException -> "access_denied"
            is java.nio.file.FileAlreadyExistsException -> "exists"
            is UnsupportedOperationException -> "unsupported"
            is SecurityException -> "security"
            is IOException -> "io"
            else -> "other"
        }
        fun osCategory(e: Exception): String = when (e) {
            is android.system.ErrnoException -> when (e.errno) {
                OsConstants.EACCES -> "access_denied"
                OsConstants.EPERM -> "not_permitted"
                OsConstants.EOPNOTSUPP -> "unsupported"
                OsConstants.ENOSYS -> "not_implemented"
                OsConstants.EXDEV -> "cross_device"
                OsConstants.EEXIST -> "exists"
                else -> "other_errno"
            }
            is SecurityException -> "security"
            else -> "other"
        }
        try {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            need(Build.VERSION.SDK_INT == 31 && context.packageName == "com.shelfpulse.ai.pairfixture")
            need(context.applicationContext.javaClass == Application::class.java)
            need(BuildConfig.MODEL_FREE && !BuildConfig.DOWNLOADABLE_ENGINE)
            need(absent(context.filesDir.toPath().resolve("downloaded_ncnn_v1")))
            val parent = context.cacheDir.toPath().toRealPath()
            val base = Files.createDirectory(parent.resolve("pair-boundary-ordinary"))
            val baseKey = key(base,true)
            boundary("admission_pass")

            phase = "ordinary_single"
            val probe = Files.write(base.resolve("probe-original"), byteArrayOf(4,5), StandardOpenOption.CREATE_NEW)
            val probeKey = key(probe,false)
            need(links(probe) == 1L && Files.readAllBytes(probe).contentEquals(byteArrayOf(4,5)))
            boundary("ordinary_single_pass")
            phase = "ordinary_force"
            force(base)
            need(key(base,true) == baseKey && key(probe,false) == probeKey && links(probe) == 1L)
            boundary("ordinary_force_pass")
            phase = "ordinary_move"
            val source = Files.createDirectory(base.resolve("probe-source"))
            val occupied = Files.createDirectory(base.resolve("probe-occupied"))
            val sourceKey = key(source,true)
            val occupiedKey = key(occupied,true)
            val leaf = Files.write(source.resolve("leaf"), byteArrayOf(6), StandardOpenOption.CREATE_NEW)
            val leafKey = key(leaf,false)
            need(links(leaf) == 1L)
            var refused = false
            try { Files.move(source,occupied) } catch (_: IOException) { refused = true }
            need(refused && key(source,true) == sourceKey && key(occupied,true) == occupiedKey)
            need(key(leaf,false) == leafKey && links(leaf) == 1L && Files.readAllBytes(leaf).contentEquals(byteArrayOf(6)))
            Files.newDirectoryStream(occupied).use { need(!it.iterator().hasNext()) }
            val moved = base.resolve("probe-moved")
            Files.move(source,moved)
            force(base)
            need(absent(source) && key(moved,true) == sourceKey && key(moved.resolve("leaf"),false) == leafKey)
            need(links(moved.resolve("leaf")) == 1L)
            boundary("ordinary_move_pass")

            phase = "ordinary_prepare"
            val legacy = Files.write(base.resolve("legacy-sentinel"), byteArrayOf(9), StandardOpenOption.CREATE_NEW)
            val legacyKey = key(legacy,false)
            val param = "7767517\n1 1\nInput data 0 1 in\n".toByteArray()
            val bin = byteArrayOf(1,2,3,4)
            val spec = DownloadedPairStore.SyntheticSpec("1.0.0", ModelCatalogContract.Receipt(1,"a".repeat(64)),
                param.size.toLong(), ModelCatalogContract.digest(param), bin.size.toLong(),
                ModelCatalogContract.digest(bin), "b".repeat(64), "c".repeat(64))
            val fixture = DownloadedPairStore.SyntheticFixture()
            var opens = 0
            val prepared = fixture.prepare(base,spec,{}, { opens++; ByteArrayInputStream(param) },
                { opens++; ByteArrayInputStream(bin) })
            val root = base.resolve("fixture_downloaded_ncnn_v1")
            val pair = root.resolve("pair-${spec.paramSha256}-${spec.binSha256}")
            val rootKey = key(root,true)
            val pairKey = key(pair,true)
            need(opens == 2 && prepared.param.parent == pair && prepared.bin.parent == pair && prepared.receipt.parent == pair)
            need(absent(root.resolve("pending")) && rootKey != baseKey)
            val ordinaryFiles = listOf(prepared.param,prepared.bin,prepared.receipt)
            val ordinaryKeys = ordinaryFiles.map { key(it,false) }
            val receipt = Files.readAllBytes(prepared.receipt)
            need(receipt.size in 1..1024)
            fun ordinaryUnchanged() {
                need(key(base,true) == baseKey && key(root,true) == rootKey && key(pair,true) == pairKey)
                need(ordinaryFiles.map { key(it,false) } == ordinaryKeys && ordinaryFiles.all { links(it) == 1L })
                need(Files.readAllBytes(prepared.param).contentEquals(param) && Files.readAllBytes(prepared.bin).contentEquals(bin) &&
                    Files.readAllBytes(prepared.receipt).contentEquals(receipt))
                need(key(legacy,false) == legacyKey && links(legacy) == 1L && Files.readAllBytes(legacy).contentEquals(byteArrayOf(9)))
                need(absent(root.resolve("pending")) && absent(base.resolve("downloaded_ncnn_v1")) &&
                    absent(context.filesDir.toPath().resolve("downloaded_ncnn_v1")))
            }
            ordinaryUnchanged()
            boundary("ordinary_prepare_pass")
            phase = "ordinary_reuse_conflict"
            val reused = fixture.prepare(base,spec,{}, { error("Reuse reopened param") }, { error("Reuse reopened bin") })
            need(reused == prepared)
            var denied = false
            var conflictOpens = 0
            try {
                fixture.prepare(base,spec.copy(receipt=ModelCatalogContract.Receipt(2,"d".repeat(64))),{},
                    { conflictOpens++; ByteArrayInputStream(param) }, { conflictOpens++; ByteArrayInputStream(bin) })
            } catch (_: DownloadedPairStore.Rejected) { denied = true }
            need(denied && conflictOpens == 0)
            ordinaryUnchanged()
            boundary("ordinary_reuse_conflict_pass")
            boundary("ordinary_complete_pass")

            phase = "hardlink_prepare"
            // Fresh, separate pair and alias outside its store namespace.
            val negativeBase = Files.createDirectory(parent.resolve("pair-boundary-hardlink"))
            val negativeRoot = negativeBase.resolve("fixture_downloaded_ncnn_v1")
            val negativePair = negativeRoot.resolve(pair.fileName)
            val negativeFixture = DownloadedPairStore.SyntheticFixture()
            var negativeOpens = 0
            val negative = negativeFixture.prepare(negativeBase,spec,{},
                { negativeOpens++; ByteArrayInputStream(param) }, { negativeOpens++; ByteArrayInputStream(bin) })
            need(negativeOpens == 2 && negative.param.parent == negativePair && negative.bin.parent == negativePair &&
                negative.receipt.parent == negativePair)
            val dirs = listOf(negativeBase,negativeRoot,negativePair)
            val dirKeys = dirs.map { key(it,true) }
            val dirStats = dirs.map { Os.lstat(it.toString()) }
            val files = listOf(negative.param,negative.bin,negative.receipt)
            val fileKeys = files.map { key(it,false) }
            val fileStats = files.map { Os.lstat(it.toString()) }
            val negativeReceipt = Files.readAllBytes(negative.receipt)
            need(negativeReceipt.size in 1..1024 && negativeReceipt.contentEquals(receipt))
            val alias = negativeBase.resolve("adversarial-hardlink")
            fun negativeUnchanged(paramLinks: Long) {
                need(dirs.map { key(it,true) } == dirKeys && files.map { key(it,false) } == fileKeys)
                for ((i,path) in dirs.withIndex()) {
                    val now = Os.lstat(path.toString())
                    need(OsConstants.S_ISDIR(now.st_mode) && statSame(now,dirStats[i]))
                }
                for ((i,path) in files.withIndex()) {
                    val now = Os.lstat(path.toString())
                    val expected = if (i == 0) paramLinks else 1L
                    need(OsConstants.S_ISREG(now.st_mode) && statSame(now,fileStats[i]) &&
                        now.st_dev == dirStats[0].st_dev && now.st_nlink == expected && links(path) == expected)
                }
                need(Files.readAllBytes(negative.param).contentEquals(param) && Files.readAllBytes(negative.bin).contentEquals(bin) &&
                    Files.readAllBytes(negative.receipt).contentEquals(negativeReceipt))
                need(absent(negativeRoot.resolve("pending")) && absent(negativeBase.resolve("downloaded_ncnn_v1")))
            }
            fun readyForLink() {
                negativeUnchanged(1)
                need(absent(alias))
                ordinaryUnchanged()
            }
            readyForLink()
            boundary("hardlink_prepare_pass")
            phase = "hardlink_jdk"
            // Explicit reproof immediately before the JDK operation.
            readyForLink()
            boundary("hardlink_jdk_preconditions_pass")
            val jdk = try { Files.createLink(alias,negative.param); "created" }
                catch (e: Exception) { jdkCategory(e) }
            boundary("hardlink_jdk_$jdk")
            if (jdk != "created") {
                // Never retry an uncertain side effect or overwrite an entry.
                phase = "hardlink_os_preconditions"
                readyForLink()
                boundary("hardlink_os_preconditions_pass")
                phase = "hardlink_os"
                val os = try { Os.link(negative.param.toString(),alias.toString()); "created" }
                    catch (e: Exception) { osCategory(e) }
                boundary("hardlink_os_$os")
                if (os != "created") {
                    phase = "hardlink_unavailable_reproof"
                    readyForLink()
                    boundary("hardlink_unavailable_unchanged")
                    throw AssertionError("ShelfPulse API31 pair boundary HOLD")
                }
            }
            phase = "hardlink_metadata"
            fun sharedLink() {
                negativeUnchanged(2)
                val aliasStat = Os.lstat(alias.toString())
                need(key(alias,false) == fileKeys[0] && links(alias) == 2L &&
                    OsConstants.S_ISREG(aliasStat.st_mode) && statSame(aliasStat,fileStats[0]) && aliasStat.st_nlink == 2L)
                need(Files.readAllBytes(alias).contentEquals(param))
            }
            sharedLink()
            boundary("hardlink_metadata_pass")
            phase = "hardlink_rejection"
            var hardDenied = false
            var hardOpens = 0
            try {
                negativeFixture.prepare(negativeBase,spec,{},
                    { hardOpens++; ByteArrayInputStream(param) }, { hardOpens++; ByteArrayInputStream(bin) })
            } catch (_: DownloadedPairStore.Rejected) { hardDenied = true }
            need(hardDenied && hardOpens == 0)
            sharedLink()
            ordinaryUnchanged()
            boundary("hardlink_rejection_pass")
            boundary("complete_pass_retained_no_activation")
        } catch (_: Exception) {
            boundary("hold_$phase")
            throw AssertionError("ShelfPulse API31 pair boundary HOLD")
        }
    }
}
