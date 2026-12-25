package com.shelfpulse.ai.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class UpdateFileProvider : FileProvider()

internal class AppUpdater(private val context: Context) {
    enum class Phase { IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY, VERIFYING,
        PERMISSION, INSTALL_READY, INSTALLER_OPENED, CANCELLED, WIFI_REQUIRED, NO_FEED, INVALID, FAILED }
    data class Status(val phase: Phase, val release: ReleaseContract.Release? = null, val progress: Int = 0, val cached: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(Status(Phase.IDLE))
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var ready: File? = null
    private var installerOpened = false
    private val dir get() = File(context.cacheDir, "verified-updates")
    private val connectivity get() = context.getSystemService(ConnectivityManager::class.java)
    private class WifiRequired : IOException()
    private class NoFeed : IOException()

    private fun wifi(): Network {
        val n = connectivity?.activeNetwork ?: throw WifiRequired()
        val c = connectivity?.getNetworkCapabilities(n) ?: throw WifiRequired()
        if (!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
            !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) throw WifiRequired()
        return n
    }

    private fun verifyWifi(n: Network) { if (wifi() != n) throw WifiRequired() }

    @Suppress("DEPRECATION")
    private fun identity(info: PackageInfo): ReleaseContract.ApkIdentity {
        val signers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            info.signingInfo?.apkContentsSigners else info.signatures
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else info.versionCode.toLong()
        return ReleaseContract.ApkIdentity(info.packageName, code, info.versionName,
            signers?.map { ReleaseContract.sha(it.toByteArray()) }?.toSet() ?: emptySet())
    }

    @Suppress("DEPRECATION")
    private fun signingFlags() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun installed() = identity(context.packageManager.getPackageInfo(context.packageName, signingFlags()))

    @Suppress("DEPRECATION")
    private fun archive(file: File): ReleaseContract.ApkIdentity = identity(requireNotNull(
        context.packageManager.getPackageArchiveInfo(file.absolutePath, signingFlags())))

    private suspend fun fetch(
        initial: String, filename: String, tag: String?, limit: Long,
        digest: String?, output: OutputStream, progress: (Long) -> Unit = {}
    ): Long {
        val network = wifi()
        val deadline = SystemClock.elapsedRealtime() + 180_000
        val coroutine = currentCoroutineContext()
        fun guard() {
            coroutine.ensureActive()
            verifyWifi(network)
            if (SystemClock.elapsedRealtime() >= deadline) throw IOException()
        }
        var url = URI(initial)
        repeat(3) {
            guard()
            val c = network.openConnection(url.toURL()) as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 12_000
                c.readTimeout = 15_000
                c.useCaches = false
                c.setRequestProperty("Accept-Encoding", "identity")
                c.setRequestProperty("User-Agent", "ShelfPulse-Android-Updater")
                val status = c.responseCode
                guard()
                if (status in listOf(301, 302, 303, 307, 308)) {
                    url = ReleaseContract.redirect(url, requireNotNull(c.getHeaderField("Location")), filename, tag)
                } else {
                    if (status == 404 && filename == ReleaseContract.METADATA) throw NoFeed()
                    if (status != 200) throw IOException()
                    require(c.getHeaderField("Content-Encoding") in listOf(null, "identity"))
                    val length = c.contentLengthLong
                    require(length == -1L || length in 1..limit)
                    if (digest != null && length != -1L) require(length == limit)
                    val total = c.inputStream.use {
                        ReleaseContract.copyExact(it, output, limit, digest, ::guard, progress)
                    }
                    require(length == -1L || total == length)
                    return total
                }
            } finally { c.disconnect() }
        }
        throw IllegalArgumentException("Too many redirects")
    }

    // Calls are UI-main-thread only. A single process owner prevents
    // overlapping check/download/verification or conflicting Activity tasks.
    private fun begin(phase: Phase, release: ReleaseContract.Release? = null,
        action: suspend () -> Unit) {
        if (job?.isCompleted == false) return
        mutable.value = Status(phase, release, cached = ready != null)
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { mutable.value = Status(Phase.CANCELLED, release, cached = ready != null); throw e }
            catch (_: WifiRequired) { mutable.value = Status(Phase.WIFI_REQUIRED, release, cached = ready != null) }
            catch (_: NoFeed) { mutable.value = Status(Phase.NO_FEED) }
            catch (_: IllegalArgumentException) { mutable.value = Status(Phase.INVALID, release, cached = ready != null) }
            catch (_: Exception) { mutable.value = Status(Phase.FAILED, release, cached = ready != null) }
        }
    }

    fun cancel() { job?.cancel() }

    fun check() {
        if (ready != null || installerOpened) return
        begin(Phase.CHECKING) {
            val release = withContext(Dispatchers.IO) {
                require(context.packageName == ReleaseContract.APP)
                val out = ByteArrayOutputStream()
                fetch(ReleaseContract.LATEST, ReleaseContract.METADATA, null,
                    ReleaseContract.MAX_METADATA.toLong(), null, out)
                ReleaseContract.parse(out.toByteArray())
            }
            val current = withContext(Dispatchers.IO) { installed() }
            if (release.versionCode <= current.versionCode) mutable.value = Status(Phase.CURRENT)
            else {
                require(ReleaseContract.metadataMatchesInstalled(release, current))
                mutable.value = Status(Phase.AVAILABLE, release)
            }
        }
    }

    fun download() {
        val s = mutable.value
        val release = s.release ?: return
        if (s.phase !in listOf(Phase.AVAILABLE, Phase.CANCELLED, Phase.WIFI_REQUIRED, Phase.FAILED) ||
            ready != null || installerOpened) return
        begin(Phase.DOWNLOADING, release) {
            var part: File? = null
            var completed: File? = null
            try {
                val result = withContext(Dispatchers.IO) {
                    val current = installed()
                    require(ReleaseContract.metadataMatchesInstalled(release, current) && release.versionCode > current.versionCode)
                    check(dir.isDirectory || dir.mkdirs())
                    // Keep one bounded cache budget, including any prior
                    // process' immutable installer files. Never auto-delete a
                    // file that a system installer could still be reading.
                    val cached = dir.listFiles()?.sumOf { it.length() } ?: throw IOException()
                    if (cached + release.sizeBytes > ReleaseContract.MAX_APK ||
                        dir.usableSpace < release.sizeBytes + 16_777_216) throw IOException()
                    val temp = File.createTempFile("update-", ".part.apk", dir)
                    part = temp
                    FileOutputStream(temp).use { out ->
                        var last = -1
                        fetch(release.apkUrl, ReleaseContract.APK, release.tag, release.sizeBytes,
                            release.sha256, out) { count ->
                            val percent = (count * 100 / release.sizeBytes).toInt()
                            if (last != percent) {
                                last = percent
                                mutable.value = Status(Phase.DOWNLOADING, release, percent)
                            }
                        }
                        out.fd.sync()
                    }
                    require(ReleaseContract.canInstall(release, installed(), archive(temp)))
                    currentCoroutineContext().ensureActive()
                    val apk = File(dir, temp.name.removeSuffix(".part.apk") + ".apk")
                    completed = apk
                    Files.move(temp.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    apk
                }
                ready = result
                mutable.value = Status(Phase.READY, release, 100, true)
            } finally {
                // withContext can discard a successful result on cancellation.
                // Both paths are owned locally until readiness is committed.
                part?.delete()
                if (ready !== completed) completed?.delete()
            }
        }
    }

    fun prepareInstall() {
        val s = mutable.value
        val r = s.release ?: return
        val file = ready ?: return
        if (s.phase !in listOf(Phase.READY, Phase.PERMISSION, Phase.INSTALL_READY,
                Phase.INSTALLER_OPENED, Phase.CANCELLED, Phase.INVALID, Phase.FAILED)) return
        begin(Phase.VERIFYING, r) {
            withContext(Dispatchers.IO) {
                require(file.isFile && file.length() == r.sizeBytes)
                val coroutine = currentCoroutineContext()
                file.inputStream().use { ReleaseContract.copyExact(it,
                    object : OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, off: Int, len: Int) {} },
                    r.sizeBytes, r.sha256, { coroutine.ensureActive() }) }
                require(ReleaseContract.canInstall(r, installed(), archive(file)))
            }
            mutable.value = Status(
                when (ReleaseContract.installerGate(true, context.packageManager.canRequestPackageInstalls())) {
                    ReleaseContract.InstallerGate.USER_INSTALLER -> Phase.INSTALL_READY
                    ReleaseContract.InstallerGate.SETTINGS_REQUIRED -> Phase.PERMISSION
                    ReleaseContract.InstallerGate.REJECTED -> Phase.INVALID
                }, r, 100, true)
        }
    }

    fun openPermissionSettings(activity: Activity) {
        if (mutable.value.phase != Phase.PERMISSION || activity.isFinishing || activity.isDestroyed) return
        try {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)))
        } catch (_: Exception) { mutable.value = Status(Phase.FAILED, mutable.value.release, cached = ready != null) }
    }

    // A second explicit click after verification, not an automatic install
    // or an automatic follow-up after settings. Android owns confirmation.
    fun openInstaller(activity: Activity) {
        val s = mutable.value
        val file = ready ?: return
        if (s.phase != Phase.INSTALL_READY || activity.isFinishing || activity.isDestroyed) return
        if (!context.packageManager.canRequestPackageInstalls()) {
            mutable.value = Status(Phase.PERMISSION, s.release, cached = true); return
        }
        try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            installerOpened = true
            mutable.value = Status(Phase.INSTALLER_OPENED, s.release, cached = true)
        } catch (_: Exception) { mutable.value = Status(Phase.FAILED, s.release, cached = true) }
    }

    // Explicit user cache removal, never on installer launch or dialog close.
    // Only the dedicated update directory and files created by this updater.
    fun discard() {
        if (job?.isCompleted == false) return
        try {
            if (dir.exists()) {
                val files = requireNotNull(dir.listFiles())
                require(files.all { it.isFile && it.name.matches(Regex("update--?[0-9]+\\.(part\\.apk|apk)")) })
                require(files.all { it.delete() })
            }
            ready = null
            installerOpened = false
            mutable.value = Status(Phase.IDLE)
        } catch (_: Exception) { mutable.value = Status(Phase.FAILED, mutable.value.release, cached = ready != null) }
    }
}
