package com.ares.analytics.service.project

import java.io.IOException
import java.nio.file.CopyOption
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Publishes a fully validated sibling directory without replacing an existing path.
 *
 * Local filesystems normally support the atomic rename. Cloud-backed providers such as
 * OneDrive can reject `ATOMIC_MOVE` even for siblings, sometimes with a generic filesystem
 * exception. In that case a plain, non-replacing move is the narrow fallback. No recursive
 * copy is used, so ARES never merges into a destination.
 */
internal fun publishProjectDirectory(staging: Path, destination: Path) {
    publishProjectDirectory(staging, destination) { source, target, options ->
        Files.move(source, target, *options)
    }
}

internal fun publishProjectDirectory(
    staging: Path,
    destination: Path,
    mover: (Path, Path, Array<out CopyOption>) -> Path,
) {
    val normalizedStaging = staging.toAbsolutePath().normalize()
    val normalizedDestination = destination.toAbsolutePath().normalize()
    require(normalizedStaging.parent == normalizedDestination.parent) {
        "Project staging and destination directories must be siblings."
    }
    if (Files.exists(normalizedDestination, LinkOption.NOFOLLOW_LINKS)) {
        throw FileAlreadyExistsException(
            normalizedDestination.toString(),
            null,
            "The destination appeared while the project was being created; nothing was replaced.",
        )
    }

    try {
        mover(
            normalizedStaging,
            normalizedDestination,
            arrayOf(StandardCopyOption.ATOMIC_MOVE),
        )
        return
    } catch (atomicFailure: IOException) {
        if (Files.exists(normalizedDestination, LinkOption.NOFOLLOW_LINKS)) {
            throw FileAlreadyExistsException(
                normalizedDestination.toString(),
                null,
                "The destination appeared while the project was being created; nothing was replaced.",
            ).also { it.addSuppressed(atomicFailure) }
        }

        try {
            mover(normalizedStaging, normalizedDestination, emptyArray())
            return
        } catch (fallbackFailure: IOException) {
            val stagingStillExists = Files.exists(normalizedStaging, LinkOption.NOFOLLOW_LINKS)
            val destinationNowExists = Files.exists(normalizedDestination, LinkOption.NOFOLLOW_LINKS)
            // Some cloud providers can report an error after completing the rename. Reconcile
            // that ambiguous result only when our unique staging entry disappeared and the
            // previously absent destination now exists.
            if (!stagingStillExists && Files.isDirectory(normalizedDestination, LinkOption.NOFOLLOW_LINKS)) {
                return
            }
            if (stagingStillExists && destinationNowExists) {
                throw FileAlreadyExistsException(
                    normalizedDestination.toString(),
                    null,
                    "The destination appeared while the project was being created; nothing was replaced.",
                ).also {
                    it.addSuppressed(atomicFailure)
                    it.addSuppressed(fallbackFailure)
                }
            }
            throw IOException(
                "ARES could not publish the completed project folder. If this location is managed by OneDrive " +
                    "or another cloud provider, wait for it to finish syncing or choose a local folder, then try again.",
                fallbackFailure,
            ).also { it.addSuppressed(atomicFailure) }
        }
    }
}
