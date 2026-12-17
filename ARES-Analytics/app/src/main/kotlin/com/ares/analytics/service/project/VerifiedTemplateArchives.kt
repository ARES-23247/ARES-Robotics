package com.ares.analytics.service.project

import com.ares.analytics.service.project.RobotProjectTemplateService.Companion.MAX_ARCHIVE_BYTES
import com.ares.analytics.service.project.RobotProjectTemplateService.Companion.MAX_ARCHIVE_ENTRIES
import com.ares.analytics.service.project.RobotProjectTemplateService.Companion.MAX_EXTRACTED_BYTES
import com.ares.analytics.service.writeFileAtomically
import com.ares.analytics.util.Sha256
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Resolves reviewed archives in offline-first order and extracts into a caller-owned staging directory. */
internal class VerifiedTemplateArchives(
    private val cacheDirectory: File,
    private val archiveDownloader: (RobotProjectTemplate, File) -> Unit,
    private val bundledResourceLoader: (String) -> InputStream?,
) {
    fun unpack(
        template: RobotProjectTemplate,
        staging: File,
        onProgress: (String) -> Unit,
    ): RobotProjectTemplateSource {
        val (archive, source) = obtainVerifiedArchive(template, onProgress)
        onProgress("Unpacking the starter into a protected staging folder…")
        extractArchive(archive, staging)
        return source
    }

    private fun obtainVerifiedArchive(
        template: RobotProjectTemplate,
        onProgress: (String) -> Unit,
    ): Pair<File, RobotProjectTemplateSource> {
        cacheDirectory.mkdirs()
        check(cacheDirectory.isDirectory) { "ARES could not create its project-template cache." }
        val cacheFile = File(cacheDirectory, "${template.id}-${template.revision}.zip")
        if (cacheFile.isFile && Sha256.fileHex(cacheFile) == template.archiveSha256) {
            return cacheFile to RobotProjectTemplateSource.VERIFIED_CACHE
        }
        if (cacheFile.exists() && !cacheFile.delete()) {
            error("A damaged cached starter could not be removed. Delete ${cacheFile.path}, then try again.")
        }

        template.bundledResourcePath?.let { resourcePath ->
            val bundled = bundledResourceLoader(resourcePath)
            if (bundled != null) {
                onProgress("Preparing the installer-bundled ${template.displayName} starter…")
                bundled.use { input ->
                    writeFileAtomically(cacheFile) { temporary ->
                        input.copyBounded(temporary, MAX_ARCHIVE_BYTES, "The bundled starter exceeded the safe archive limit.")
                        check(Sha256.fileHex(temporary) == template.archiveSha256) {
                            "The installer-bundled starter did not match its reviewed SHA-256. Reinstall ARES Robotics Studio before creating a project."
                        }
                    }
                }
                return cacheFile to RobotProjectTemplateSource.VERIFIED_BUNDLED
            }
        }

        onProgress("Downloading the pinned ${template.displayName} starter once for offline reuse…")
        writeFileAtomically(cacheFile) { temporary ->
            archiveDownloader(template, temporary)
            val actualHash = Sha256.fileHex(temporary)
            check(actualHash == template.archiveSha256) {
                "The downloaded starter did not match its reviewed SHA-256. Expected ${template.archiveSha256}; got $actualHash."
            }
        }
        return cacheFile to RobotProjectTemplateSource.VERIFIED_DOWNLOAD
    }

    private fun extractArchive(archive: File, destination: File) {
        var entryCount = 0
        var extractedBytes = 0L
        var archiveRoot: String? = null
        ZipInputStream(BufferedInputStream(archive.inputStream())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entryCount++
                check(entryCount <= MAX_ARCHIVE_ENTRIES) { "The starter archive contains too many files." }
                val rawName = entry.name
                check(rawName.isNotBlank() && !rawName.contains('\\')) { "The starter archive contains an invalid path." }
                val parts = rawName.split('/').filter(String::isNotEmpty)
                if (parts.isEmpty()) continue
                val root = parts.first()
                if (archiveRoot == null) archiveRoot = root
                check(root == archiveRoot) { "The starter archive contains multiple roots." }
                if (parts.size == 1) continue
                val relative = parts.drop(1).joinToString(File.separator)
                val target = File(destination, relative).canonicalFile
                check(target.toPath().startsWith(destination.canonicalFile.toPath())) {
                    "The starter archive attempted to write outside the new project."
                }
                if (entry.isDirectory) {
                    check(target.mkdirs() || target.isDirectory) { "Could not create ${target.path}." }
                } else {
                    check(target.parentFile.mkdirs() || target.parentFile.isDirectory) { "Could not create ${target.parent}." }
                    extractedBytes += zip.copyBounded(
                        target,
                        MAX_EXTRACTED_BYTES - extractedBytes,
                        "The starter expanded beyond its safe size limit.",
                    )
                }
                zip.closeEntry()
            }
        }
        check(entryCount > 0 && archiveRoot != null) { "The starter archive was empty." }
        listOf("gradlew", "ares").forEach { scriptName ->
            File(destination, scriptName).takeIf(File::isFile)?.let { wrapper ->
                // Official starter ZIPs are also consumed on Windows and may carry CRLF. A CR in
                // the shebang makes macOS look for an executable literally named `bash\r`.
                val bytes = wrapper.readBytes()
                if (bytes.contains('\r'.code.toByte())) {
                    wrapper.writeBytes(bytes.filterNot { it == '\r'.code.toByte() }.toByteArray())
                }
                wrapper.setExecutable(true, false)
            }
        }
    }
}

internal fun downloadTemplateArchive(template: RobotProjectTemplate, destination: File) {
    val connection = URL(template.archiveUrl).openConnection() as HttpURLConnection
    connection.instanceFollowRedirects = true
    connection.connectTimeout = 15_000
    connection.readTimeout = 60_000
    connection.setRequestProperty("Accept", "application/zip")
    connection.setRequestProperty("User-Agent", "ARES-Analytics/${template.aresVersion}")
    try {
        check(connection.responseCode in 200..299) {
            "The official starter download failed with HTTP ${connection.responseCode}. Check the internet connection and try again."
        }
        val announcedLength = connection.contentLengthLong
        check(announcedLength < 0 || announcedLength <= MAX_ARCHIVE_BYTES) { "The starter archive is unexpectedly large." }
        connection.inputStream.use { input ->
            input.copyBounded(destination, MAX_ARCHIVE_BYTES, "The starter archive exceeded the safe download limit.")
        }
    } finally {
        connection.disconnect()
    }
}

/** Leaves the input open so the same byte budget can span multiple entries in a ZIP stream. */
internal fun InputStream.copyBounded(destination: File, remaining: Long, limitMessage: String): Long {
    var copied = 0L
    BufferedOutputStream(destination.outputStream()).use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            check(count <= remaining - copied) { limitMessage }
            output.write(buffer, 0, count)
            copied += count
        }
    }
    return copied
}
