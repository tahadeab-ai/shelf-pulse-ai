package com.shelfpulse.ai.modeldownload

import android.app.Application
import android.os.Build
import android.os.Bundle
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
}
