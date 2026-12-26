package com.shelfpulse.ai.update

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference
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
        PERMISSION, INSTALL_READY, INSTALLER_OPENED, INSTALLER_UNAVAILABLE, PROTECTED, CLEANUP_FAILED,
        CANCELLED, WIFI_REQUIRED, NO_FEED, INVALID, FAILED, RETAINED_UNAVAILABLE }
    data class Status(val phase: Phase, val release: ReleaseContract.Release? = null, val progress: Int = 0, val cached: Boolean = false, val handedOff: Boolean = false, val retainedSelection: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dir get() = File(context.cacheDir, "verified-updates")
    private val preferences get() = context.getSharedPreferences("ota_preferences", Context.MODE_PRIVATE)
    private val handoffs get() = context.getSharedPreferences("ota_handoffs", Context.MODE_PRIVATE)
    private val foreground = mutableSetOf<Activity>()
    private var verifiedOwner: WeakReference<Activity>? = null
    private var cleanupBlocked = runCatching {
        preferences.getBoolean("cleanup_blocked", false) || dir.exists() && (dir.listFiles()?.any {
            !it.isFile || Files.isSymbolicLink(it.toPath()) || !ReleaseContract.isManagedFile(it.name) ||
                !ReleaseContract.isHandoff(it.name)
        } != false)
    }.getOrDefault(true)
    private fun markCleanupBlocked() {
        cleanupBlocked = true
        // A surviving orphan also blocks after restart if this write fails.
        runCatching { check(preferences.edit().putBoolean("cleanup_blocked", true).commit()) }
    }
    private val mutable = MutableStateFlow(Status(if (cleanupBlocked) Phase.CLEANUP_FAILED else Phase.IDLE))
    val state = mutable.asStateFlow()
    private val auto = MutableStateFlow(runCatching { preferences.getBoolean("auto_check", false) }.getOrDefault(false))
    val autoCheckEnabled = auto.asStateFlow()
    private var job: Job? = null
    private var autoJob = false
    private var ready: File? = null
    private var retainedSelection = false
    private fun status(phase: Phase, release: ReleaseContract.Release? = null, progress: Int = 0) =
        Status(if (cleanupBlocked) Phase.CLEANUP_FAILED else phase, release, progress,
            ready != null, ready?.let { ReleaseContract.isHandoff(it.name) } == true,
            ready != null && retainedSelection)

    private fun active(activity: Activity): Boolean =
        activity in foreground && !activity.isFinishing && !activity.isDestroyed &&
            (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    fun foregroundChanged(activity: Activity, started: Boolean) {
        if (started) {
            foreground.add(activity)
            maybeAutoCheck()
        } else {
            foreground.remove(activity)
            if (verifiedOwner?.get() === activity) {
                verifiedOwner = null
                if (mutable.value.phase == Phase.INSTALL_READY)
                    mutable.value = status(Phase.READY, mutable.value.release)
            }
            if (foreground.isEmpty() && autoJob) job?.cancel()
        }
    }

    fun setAutoCheckEnabled(enabled: Boolean) {
        try {
            check(preferences.edit().putBoolean("auto_check", enabled).commit())
            auto.value = enabled
            if (!enabled && autoJob) job?.cancel()
            if (enabled) maybeAutoCheck()
        } catch (_: Exception) {
            mutable.value = status(Phase.FAILED, mutable.value.release)
        }
    }

    private fun maybeAutoCheck() {
        if (cleanupBlocked || ready != null || job?.isCompleted == false || !auto.value || foreground.isEmpty()) return
        try {
            val now = System.currentTimeMillis()
            if (!ReleaseContract.autoCheckDue(auto.value, true, runCatching { wifi() }.isSuccess,
                    now, preferences.getLong("last_auto_check", 0L))) return
            check(preferences.edit().putLong("last_auto_check", now).commit())
            checkInternal(true)
        } catch (_: Exception) {
            mutable.value = status(Phase.FAILED, mutable.value.release)
        }
    }

    private val connectivity get() = context.getSystemService(ConnectivityManager::class.java)
    private class WifiRequired : IOException()
    private class NoFeed : IOException()
    private class CacheLimit : IOException()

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
            signers?.map { ReleaseContract.sha(it.toByteArray()) }?.toSet() ?: emptySet(),
            (requireNotNull(info.applicationInfo).flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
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

    // Calls are UI-main-thread only. Cancellation must fully drain before
    // any new operation; a cancelling Job is not yet completed.
    private fun begin(phase: Phase, release: ReleaseContract.Release? = null,
        automatic: Boolean = false, action: suspend () -> Unit) {
        if (cleanupBlocked || job?.isCompleted == false) return
        autoJob = automatic
        mutable.value = status(phase, release)
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { mutable.value = status(Phase.CANCELLED, release); throw e }
            catch (_: WifiRequired) { mutable.value = status(Phase.WIFI_REQUIRED, release) }
            catch (_: NoFeed) { mutable.value = status(Phase.NO_FEED) }
            catch (_: CacheLimit) { mutable.value = status(Phase.PROTECTED, release) }
            catch (_: IllegalArgumentException) { mutable.value = status(Phase.INVALID, release) }
            catch (_: Exception) { mutable.value = status(Phase.FAILED, release) }
            finally { autoJob = false }
        }
    }

    fun cancel() { job?.cancel() }

    private fun record(name: String): ReleaseContract.Handoff? =
        ReleaseContract.handoff(handoffs.getString(name, null))

    private suspend fun verifyFileBytes(file: File, size: Long, digest: String) {
        require(size in 1..ReleaseContract.MAX_APK &&
            Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) && file.length() == size)
        val coroutine = currentCoroutineContext()
        file.inputStream().use { ReleaseContract.copyExact(it,
            object : OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, off: Int, len: Int) {} },
            size, digest, { coroutine.ensureActive() }) }
    }

    private suspend fun verifyFile(file: File, r: ReleaseContract.Release) {
        verifyFileBytes(file, r.sizeBytes, r.sha256)
        require(ReleaseContract.canInstall(r, installed(), archive(file)))
    }

    fun check() = checkInternal(false)

    // Explicitly retire the selected UI slot, never the potentially
    // installer-owned file or its ledger. A matching current feed can reuse it.
    fun releaseSelectionAndCheck() {
        val file = ready ?: return
        if (cleanupBlocked || job?.isCompleted == false || !ReleaseContract.isHandoff(file.name)) return
        verifiedOwner = null
        ready = null
        retainedSelection = false
        checkInternal(false)
    }

    private fun forgetMissingSelection(file: File, release: ReleaseContract.Release): Boolean {
        if (ready != file || !UpdateCacheOwnership.isDefinitelyMissing(file)) return false
        // The cache may evict an APK, but a missing directory entry is not
        // permission to remove any ledger record or unrelated/protected path.
        verifiedOwner = null
        ready = null
        val wasRetained = retainedSelection
        retainedSelection = false
        mutable.value = if (wasRetained) status(Phase.RETAINED_UNAVAILABLE) else status(Phase.AVAILABLE, release)
        return true
    }

    /** Explicit user retry of a previously verified, locally retained APK.
     * The ledger is only a digest/code locator: verify bytes and signed identity
     * afresh, no network, no installer handoff, and no changes to cache/ledger.
     */
    fun retryRetainedUpdate() {
        if (ready != null || cleanupBlocked || job?.isCompleted == false) return
        verifiedOwner = null
        retainedSelection = false
        val prior = mutable.value.release?.takeIf { it.apkUrl.isNotBlank() }
        begin(Phase.VERIFYING, prior) {
            val recovered = try {
                withContext(Dispatchers.IO) {
                    val current = installed()
                    require(current.applicationId == ReleaseContract.APP)
                    val entries = if (dir.exists()) requireNotNull(dir.listFiles()) else emptyArray<File>()
                    require(entries.size <= ReleaseContract.MAX_RETAINED_SCAN)
                    val known = entries.mapNotNull { file ->
                        if (!ReleaseContract.isHandoff(file.name)) null
                        else record(file.name)?.let { file.name to it }
                    }
                    val selected = ReleaseContract.latestRetained(known, current.versionCode)
                        ?: return@withContext null
                    val file = File(dir, selected.first)
                    require(Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    val size = file.length()
                    // Do not ask Android to parse an unverified retained archive.
                    verifyFileBytes(file, size, selected.second.sha256)
                    val local = ReleaseContract.localRetainedRelease(selected.second, current,
                        archive(file), size) ?: return@withContext null
                    file to local
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (recovered == null) {
                mutable.value = status(Phase.RETAINED_UNAVAILABLE, prior)
            } else {
                ready = recovered.first
                retainedSelection = true
                mutable.value = status(Phase.READY, recovered.second, 100)
            }
        }
    }

    private fun checkInternal(automatic: Boolean) {
        if (ready != null || cleanupBlocked) return
        begin(Phase.CHECKING, automatic = automatic) {
            val release = withContext(Dispatchers.IO) {
                require(context.packageName == ReleaseContract.APP)
                val out = ByteArrayOutputStream()
                fetch(ReleaseContract.LATEST, ReleaseContract.METADATA, null,
                    ReleaseContract.MAX_METADATA.toLong(), null, out)
                ReleaseContract.parse(out.toByteArray())
            }
            val current = withContext(Dispatchers.IO) { installed() }
            if (release.versionCode <= current.versionCode) mutable.value = status(Phase.CURRENT)
            else {
                require(ReleaseContract.metadataMatchesInstalled(release, current))
                // Only a manual check may recover a matching previous handoff
                // after process death. The ledger is only a locator: the file
                // is still independently reverified, never trusted by name.
                val matching = if (automatic) null else withContext(Dispatchers.IO) {
                    val entries = if (dir.exists()) requireNotNull(dir.listFiles()) else emptyArray<File>()
                    val wanted = ReleaseContract.Handoff(release.versionCode, release.sha256)
                    val found = entries.filter { ReleaseContract.isHandoff(it.name) && record(it.name) == wanted }
                    require(found.size <= 1)
                    found.singleOrNull()?.also { verifyFile(it, release) }
                }
                ready = matching
                retainedSelection = false
                mutable.value = status(if (matching != null) Phase.READY else Phase.AVAILABLE, release)
            }
        }
    }

    fun download() {
        val s = mutable.value
        val release = s.release ?: return
        if (s.phase !in listOf(Phase.AVAILABLE, Phase.CANCELLED, Phase.WIFI_REQUIRED, Phase.FAILED, Phase.RETAINED_UNAVAILABLE) ||
            release.apkUrl.isBlank() || ready != null || cleanupBlocked) return
        begin(Phase.DOWNLOADING, release) {
            var part: File? = null
            var completed: File? = null
            try {
                val result = withContext(Dispatchers.IO) {
                    val current = installed()
                    require(ReleaseContract.metadataMatchesInstalled(release, current) && release.versionCode > current.versionCode)
                    check(dir.isDirectory || dir.mkdirs())
                    // Reuse an exact prior handed-off file only after a fresh full verification.
                    val wanted = ReleaseContract.Handoff(release.versionCode, release.sha256)
                    val reusable = requireNotNull(dir.listFiles()).filter { ReleaseContract.isHandoff(it.name) && record(it.name) == wanted }
                    require(reusable.size <= 1)
                    reusable.singleOrNull()?.let { verifyFile(it, release); return@withContext it }
                    // Keep one bounded cache budget, including any prior
                    // process' immutable installer files. Never auto-delete a
                    // file that a system installer could still be reading.
                    val cached = dir.listFiles()?.sumOf { it.length() } ?: throw IOException()
                    if (cached + release.sizeBytes > ReleaseContract.MAX_APK) throw CacheLimit()
                    if (dir.usableSpace < release.sizeBytes + 16_777_216) throw IOException()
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
                retainedSelection = false
                mutable.value = status(Phase.READY, release, 100)
            } finally {
                // withContext can discard a successful result on cancellation.
                // Both paths are owned locally until readiness is committed.
                val paths = listOfNotNull(part, completed?.takeIf { ready !== it })
                if (paths.map { !it.exists() || it.delete() }.any { !it }) {
                    markCleanupBlocked()
                    mutable.value = status(Phase.CLEANUP_FAILED, release)
                }
            }
        }
    }

    fun prepareInstall(activity: Activity) {
        val s = mutable.value
        val r = s.release ?: return
        val file = ready ?: return
        if (!active(activity) || s.phase !in listOf(Phase.READY, Phase.PERMISSION, Phase.INSTALL_READY,
                Phase.INSTALLER_OPENED, Phase.INSTALLER_UNAVAILABLE, Phase.PROTECTED, Phase.CANCELLED,
                Phase.INVALID, Phase.FAILED)) return
        verifiedOwner = null
        begin(Phase.VERIFYING, r) {
            if (forgetMissingSelection(file, r)) return@begin
            try {
                withContext(Dispatchers.IO) { verifyFile(file, r) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Also cover eviction while the IO verifier was reading.
                if (forgetMissingSelection(file, r)) return@begin
                throw e
            }
            if (forgetMissingSelection(file, r)) return@begin
            if (!active(activity)) {
                mutable.value = status(Phase.READY, r, 100)
                return@begin
            }
            verifiedOwner = WeakReference(activity)
            mutable.value = status(
                when (ReleaseContract.installerGate(true, context.packageManager.canRequestPackageInstalls())) {
                    ReleaseContract.InstallerGate.USER_INSTALLER -> Phase.INSTALL_READY
                    ReleaseContract.InstallerGate.SETTINGS_REQUIRED -> Phase.PERMISSION
                    ReleaseContract.InstallerGate.REJECTED -> Phase.INVALID
                }, r, 100)
        }
    }

    fun openPermissionSettings(activity: Activity) {
        if (mutable.value.phase != Phase.PERMISSION || !active(activity)) return
        try {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)))
        } catch (_: Exception) { mutable.value = status(Phase.FAILED, mutable.value.release) }
    }

    @Suppress("DEPRECATION")
    private fun resolveInstaller(intent: Intent): ComponentName? {
        val candidates = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { resolve ->
                val info = resolve.activityInfo ?: return@mapNotNull null
                val app = info.applicationInfo ?: return@mapNotNull null
                ReleaseContract.InstallerCandidate(info.packageName, info.name,
                    app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                    info.exported, info.enabled && app.enabled)
            }
        return ReleaseContract.trustedInstaller(candidates)?.let { ComponentName(it.packageName, it.className) }
    }

    // Explicit user action after verification on this same resumed Activity.
    // Rename before durable recording; the .handoff.apk suffix is protected
    // even if the process dies or recording fails. No generic implicit read
    // grant and no blind cleanup of paths that another process might read.
    fun openInstaller(activity: Activity) {
        val s = mutable.value
        val r = s.release ?: return
        val file = ready ?: return
        if (cleanupBlocked || job?.isCompleted == false || s.phase != Phase.INSTALL_READY ||
            !active(activity) || verifiedOwner?.get() !== activity) return
        if (!context.packageManager.canRequestPackageInstalls()) {
            mutable.value = status(Phase.PERMISSION, r); return
        }
        verifiedOwner = null
        if (forgetMissingSelection(file, r)) return
        try {
            // Resolve the exact prospective protected URI before changing any
            // cache ownership. Constructing/querying an Intent grants nothing.
            val selection = UpdateCacheOwnership.resolveThenProtect(file, dir) { target ->
                val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", target)
                val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                val installer = resolveInstaller(intent) ?: return@resolveThenProtect null
                intent.setComponent(installer)
            }
            if (selection == null) {
                mutable.value = status(Phase.INSTALLER_UNAVAILABLE, r)
                return
            }
            val (protectedFile, exactIntent) = selection
            ready = protectedFile
            val wanted = ReleaseContract.Handoff(r.versionCode, r.sha256)
            val old = record(protectedFile.name)
            require(old == null && !handoffs.contains(protectedFile.name) || old == wanted)
            check(handoffs.edit().putString(protectedFile.name, wanted.encoded()).commit())
            exactIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.startActivity(exactIntent)
            mutable.value = status(Phase.INSTALLER_OPENED, r)
        } catch (_: Exception) {
            if (ready?.let { forgetMissingSelection(it, r) } != true)
                mutable.value = status(Phase.FAILED, r)
        }
    }

    // Explicit discard only. A handed-off file remains protected unless the
    // actual installed code proves that recorded target has become obsolete.
    // Unknown/orphan handoff markers are never silently deleted or expired.
    fun discard() {
        if (job?.isCompleted == false) return
        verifiedOwner = null
        try {
            val currentCode = runCatching { installed().versionCode }.getOrNull()
            var retained = false
            if (dir.exists()) {
                val files = requireNotNull(dir.listFiles())
                require(files.all { it.isFile && !Files.isSymbolicLink(it.toPath()) && ReleaseContract.isManagedFile(it.name) })
                for (file in files) {
                    val marker = if (ReleaseContract.isHandoff(file.name)) record(file.name) else null
                    if (ReleaseContract.mayDiscard(file.name, marker, currentCode)) {
                        check(file.delete())
                        if (file == ready) ready = null
                        if (marker != null) check(handoffs.edit().remove(file.name).commit())
                    } else retained = true
                }
            }
            // A previous delete may have succeeded just before its ledger
            // commit failed. Reconcile only an obsolete, known missing path.
            val stale = handoffs.all.filter { (name, value) ->
                ReleaseContract.isHandoff(name) && !File(dir, name).exists() &&
                    ReleaseContract.mayDiscard(name, ReleaseContract.handoff(value as? String), currentCode)
            }.keys
            if (stale.isNotEmpty()) {
                val edit = handoffs.edit()
                stale.forEach { edit.remove(it) }
                check(edit.commit())
            }
            if (ready?.exists() == false) ready = null
            check(preferences.edit().putBoolean("cleanup_blocked", false).commit())
            cleanupBlocked = false
            mutable.value = status(if (retained) Phase.PROTECTED else Phase.IDLE, if (ready != null) mutable.value.release else null)
        } catch (_: Exception) {
            markCleanupBlocked()
            mutable.value = status(Phase.CLEANUP_FAILED, mutable.value.release)
        }
    }
}
