package com.shelfpulse.ai.update

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption

internal object UpdateCacheOwnership {
    // A symlink (even dangling) or indeterminate lookup is not proof of eviction.
    fun isDefinitelyMissing(file: File): Boolean =
        runCatching { Files.notExists(file.toPath(), NOFOLLOW_LINKS) }.getOrDefault(false)

    /** Resolver may inspect the target URI but must not grant or launch it. */
    fun <T : Any> resolveThenProtect(file: File, directory: File, resolve: (File) -> T?): Pair<File, T>? {
        require(file.parentFile == directory && ReleaseContract.isManagedFile(file.name) &&
            !file.name.endsWith(".part.apk") && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        val protected = ReleaseContract.isHandoff(file.name)
        val target = if (protected) file else File(directory, file.name.removeSuffix(".apk") + ".handoff.apk")
        if (!protected) require(isDefinitelyMissing(target))
        val selected = resolve(target) ?: return null
        if (!protected) Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return target to selected
    }
}
