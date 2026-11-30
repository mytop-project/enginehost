package dev.enginehost

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * One game's save backups (mytop-project/tracker#238): a dated copy of its save folders,
 * listed and restored from its page.
 *
 * Enginehost does not change where an engine saves and cannot snapshot an engine, so
 * this is a copy of the files the engine keeps, never a save state. A backup is a
 * folder named for the moment it was taken under the game's own backups folder
 * ([folderFor]), with one subfolder per save folder backed up. Nothing here ever
 * overwrites a backup, follows a symbolic link, or deletes a save: a restore first
 * backs the current saves up, then copies the backup's files over them, so a save the
 * backup does not have stays where it is. Free of the Context, so it is unit tested.
 */
object SaveBackups {
    /** One backup: where it is, when it was taken (from its name) and its size. */
    class Backup(val folder: File, val takenAt: Long, val bytes: Long?) {
        val partial: Boolean get() = folder.name.endsWith(PARTIAL_SUFFIX)
    }

    /** What a copy did: files copied, and files that could not be (unreadable, or a link that was skipped). */
    class Copied(val files: Int, val skipped: Int)

    class Restored(val copied: Copied, val safetyBackup: File?)

    class NoSavesCopied(val skipped: Int) : IOException()
    class BackupUnavailable : IOException()
    class SafetyBackupFailed(cause: IOException) : IOException(cause)

    private const val BACKUPS = "save-backups"
    private const val STAMP = "yyyy-MM-dd'T'HH-mm-ss"
    private const val STAGING_PREFIX = ".save-backup-"
    private const val PARTIAL_SUFFIX = "-partial"
    private val backupName = Regex("""(\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2})(Z?)(?:-(\d+))?(?:-partial)?""")

    private fun utcTimestamp() = SimpleDateFormat(STAMP, Locale.ROOT).apply {
        isLenient = false
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /**
     * [gameFolder]'s backups under [root] (the save location's root, beside its `saves`):
     * named for the game's folder plus a short digest of its path, as its synced saves are,
     * so two games with one folder name keep apart.
     */
    fun folderFor(root: File, gameFolder: File): File =
        File(File(root, BACKUPS), SaveLocationStore.syncedFolderIn(root, gameFolder).name)

    /** Backs [sources] up into a new dated folder in [backups]; never into one that exists. */
    fun backUp(sources: List<File>, backups: File, now: Long, onFile: (Int) -> Unit = {}): Pair<File, Copied> =
        checkNotNull(backUp(sources, backups, now, requireComplete = false, onFile = onFile))

    private fun backUp(
        sources: List<File>,
        backups: File,
        now: Long,
        requireComplete: Boolean,
        onFile: (Int) -> Unit,
    ): Pair<File, Copied>? {
        val base = utcTimestamp().format(Date(now)) + "Z"
        requireOutsideSources(backups, sources)
        if (Files.isSymbolicLink(backups.toPath())) throw IOException("The save backup folder was redirected")
        Files.createDirectories(backups.toPath())
        val staging = Files.createTempDirectory(backups.toPath(), STAGING_PREFIX).toFile()
        try {
            var files = 0
            var skipped = 0
            for ((source, name) in named(sources)) {
                val copied = copyTree(source, File(staging, name)) { onFile(files + it) }
                files += copied.files
                skipped += copied.skipped
            }
            if (requireComplete && skipped > 0) {
                throw IOException("Could not back up all current saves before restoring")
            }
            if (files == 0) {
                if (requireComplete) return null
                throw NoSavesCopied(skipped)
            }
            val target = synchronized(this) {
                val marker = if (skipped > 0) PARTIAL_SUFFIX else ""
                var candidate = File(backups, base + marker)
                var suffix = 2
                while (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    candidate = File(backups, "$base-${suffix++}$marker")
                }
                Files.move(staging.toPath(), candidate.toPath()).toFile()
            }
            return target to Copied(files, skipped)
        } finally {
            staging.deleteRecursively()
        }
    }

    /** The backups in [backups], newest first. Sizes are measured, so not for the main thread. */
    fun list(backups: File): List<Backup> {
        if (Files.notExists(backups.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (!Files.isDirectory(backups.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("The save backup folder is unavailable")
        val folders = backups.listFiles() ?: throw IOException("Cannot list the save backup folder")
        val localTimestamp = SimpleDateFormat(STAMP, Locale.ROOT).apply { isLenient = false }
        val utcTimestamp = utcTimestamp()
        return folders
            .mapNotNull { folder ->
                val name = backupName.matchEntire(folder.name) ?: return@mapNotNull null
                val path = folder.toPath()
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return@mapNotNull null
                val stamp = name.groupValues[1]
                val timestamp = if (name.groupValues[2] == "Z") utcTimestamp else localTimestamp
                val takenAt = runCatching { timestamp.parse(stamp)?.time }.getOrNull()
                    // In a different time zone the old local time can fall in a daylight-saving gap.
                    ?: runCatching { utcTimestamp.parse(stamp)?.time }.getOrNull()
                    ?: return@mapNotNull null
                val bytes = try {
                    sizeOf(path) ?: return@mapNotNull null
                } catch (_: java.nio.file.NoSuchFileException) {
                    if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return@mapNotNull null
                    null
                } catch (_: IOException) {
                    null
                }
                Backup(folder, takenAt, bytes)
            }
            .sortedWith(compareByDescending<Backup> { it.takenAt }.thenByDescending {
                backupName.matchEntire(it.folder.name)?.groupValues?.get(3)?.toIntOrNull() ?: 1
            }.thenBy { it.folder.name })
    }

    /**
     * Puts [backup] back: [sources] are backed up into [backups] first, then the backup's
     * files are copied over them. Files the backup does not hold are left alone.
     * [onFile] counts copies across both phases. [Restored.copied] counts only the restore.
     */
    fun restore(backup: File, sources: List<File>, backups: File, now: Long, onFile: (Int) -> Unit = {}): Restored {
        if (!backupAvailable(backup, backups)) throw BackupUnavailable()
        val entries = backup.list()?.takeIf { it.isNotEmpty() } ?: throw BackupUnavailable()
        // Keep the same source names in the safety copy even if a folder is currently absent.
        val safety = try {
            backUp(sources, backups, now, requireComplete = true, onFile = onFile)
        } catch (error: IOException) {
            throw SafetyBackupFailed(error)
        }
        if (!backupAvailable(backup, backups)) throw BackupUnavailable()
        val destinations = named(sources)
        val destinationNames = destinations.map { (_, name) -> name }.toSet()
        var files = 0
        val safetyFiles = safety?.second?.files ?: 0
        // A backup can have folders from a previous save layout. Report those as left out.
        var skipped = entries.count { it !in destinationNames }
        for ((source, name) in destinations) {
            val from = File(backup, name)
            val copied = copyTree(from, source, overwrite = true) { onFile(safetyFiles + files + it) }
            files += copied.files
            skipped += copied.skipped
        }
        return Restored(Copied(files, skipped), safety?.first)
    }

    private fun backupAvailable(backup: File, backups: File): Boolean {
        val root = backups.toPath().toAbsolutePath().normalize()
        val copy = backup.toPath().toAbsolutePath().normalize()
        return copy.parent == root && backupName.matches(copy.fileName.toString()) &&
            Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(copy, LinkOption.NOFOLLOW_LINKS)
    }

    /** Copies [sources] into a new folder named for the game inside [destination], for the person to keep elsewhere. */
    fun copyTo(sources: List<File>, destination: File, name: String, onFile: (Int) -> Unit = {}): Pair<File, Copied> {
        requireOutsideSources(destination, sources)
        val staging = Files.createTempDirectory(destination.toPath(), ".save-export-").toFile()
        try {
            var files = 0
            var skipped = 0
            for ((source, sub) in named(sources, ignoreCase = true)) {
                val copied = copyTree(source, File(staging, sub)) { onFile(files + it) }
                files += copied.files
                skipped += copied.skipped
            }
            if (files == 0) throw NoSavesCopied(skipped)
            return publishExport(staging, destination, name, sources) to Copied(files, skipped)
        } finally {
            staging.deleteRecursively()
        }
    }

    @Synchronized
    private fun publishExport(staging: File, destination: File, name: String, sources: List<File>): File {
        var suffix = 1
        while (true) {
            val candidate = File(destination, if (suffix == 1) name else "$name $suffix")
            suffix++
            if (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            requireOutsideSources(candidate, sources)
            try {
                return Files.move(staging.toPath(), candidate.toPath()).toFile()
            } catch (_: FileAlreadyExistsException) {
                // Another process created the target after the existence check.
            }
        }
    }

    private fun requireOutsideSources(target: File, sources: List<File>) {
        val path = target.canonicalFile.toPath()
        require(sources.none { path.startsWith(it.canonicalFile.toPath()) }) {
            "Choose a destination outside the game's save folders."
        }
    }

    /** Each source with the subfolder name it is kept under: its own name, made unique. */
    private fun named(sources: List<File>, ignoreCase: Boolean = false): List<Pair<File, String>> {
        val used = mutableSetOf<String>()
        return sources.map { source ->
            val base = source.name.ifBlank { "saves" }
            var name = base
            var n = 2
            while (!used.add(if (ignoreCase) name.lowercase(Locale.ROOT) else name)) {
                name = "${if (ignoreCase) base else source.name}-${n++}"
            }
            source to name
        }
    }

    /**
     * Copies the regular files under [from] to [to], keeping their places. Symbolic links
     * are neither followed nor copied, so nothing outside [from] is read; an existing file
     * is replaced only with [overwrite].
     */
    private fun copyTree(from: File, to: File, overwrite: Boolean = false, onFile: (Int) -> Unit): Copied {
        val root = from.toPath()
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return Copied(0, 0)
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return Copied(0, 1)
        var files = 0
        var skipped = 0
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                return try {
                    val target = to.toPath().resolve(root.relativize(dir).toString())
                    if (Files.isSymbolicLink(target)) {
                        skipped++
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    Files.createDirectories(target)
                    FileVisitResult.CONTINUE
                } catch (_: IOException) {
                    skipped++
                    FileVisitResult.SKIP_SUBTREE
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) {
                    skipped++
                    return FileVisitResult.CONTINUE
                }
                val target = to.toPath().resolve(root.relativize(file).toString())
                if (overwrite && Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                ) {
                    skipped++
                    return FileVisitResult.CONTINUE
                }
                try {
                    // Publish only complete files, including in a partial backup or export.
                    val staged = Files.createTempFile(target.parent, ".save-copy-", ".tmp")
                    try {
                        Files.copy(file, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                        if (overwrite) {
                            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } else {
                            Files.move(staged, target)
                        }
                    } finally {
                        runCatching { Files.deleteIfExists(staged) }
                    }
                    onFile(++files)
                } catch (_: IOException) {
                    skipped++
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                skipped++
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) skipped++
                return FileVisitResult.CONTINUE
            }
        })
        return Copied(files, skipped)
    }

    /** Null when the folder has no regular files. A zero-byte save still counts. */
    private fun sizeOf(root: Path): Long? {
        var bytes = 0L
        var hasFiles = false
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) {
                    hasFiles = true
                    bytes += attrs.size()
                }
                return FileVisitResult.CONTINUE
            }

        })
        return bytes.takeIf { hasFiles }
    }
}
