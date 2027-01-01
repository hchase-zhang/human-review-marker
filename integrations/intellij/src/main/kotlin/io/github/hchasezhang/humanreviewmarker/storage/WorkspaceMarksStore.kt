package io.github.hchasezhang.humanreviewmarker.storage

import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.MARKS_DIRECTORY
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.isPathAtOrUnder
import io.github.hchasezhang.humanreviewmarker.core.mapRelativePathUnderRename
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

data class MarksDeletionResult(
    val status: MarksTransactionStatus,
    val removedMarks: Int,
)

/** A rename or move between roots expressed with workspace-root-relative POSIX paths. */
data class PathRename(
    val oldRootDirectory: Path,
    val oldRelativePath: String,
    val newRootDirectory: Path,
    val newRelativePath: String,
)

/**
 * Owns the per-root marks files:
 *   <rootDirectory>/.human-review-marker/marks.json
 *
 * Reads come from the per-root cache kept in sync with the file. All writes go
 * through read-modify-write transactions in [MarksPersistence], so concurrent
 * operations for one root are serialized by that persistence instance's lock.
 * `storeLock` only protects the `entries`/`rootKeys` maps and `disposed` flag;
 * disk IO and transactions never run while holding `storeLock`.
 *
 * Root directories are keyed by a stable key resolved once on first load (the
 * real path when available, otherwise the normalized absolute path). Reads and
 * removals reuse the cached key without touching the file system, so an entry
 * stays reachable after its directory disappears, and callers must pass a
 * consistent root path spelling for a given root.
 */
open class WorkspaceMarksStore(
    private val storageAdapter: MarksStorageAdapter,
    private val logMessage: (String) -> Unit,
    private val retryDelayMilliseconds: Long = MarksPersistence.DEFAULT_RETRY_DELAY_MILLISECONDS,
    private val retryScheduler: MarksRetryScheduler = DefaultMarksRetryScheduler,
) {
    private val entries = ConcurrentHashMap<String, RootEntry>()
    private val rootKeys = ConcurrentHashMap<String, String>()
    private val storeLock = Any()

    @Volatile
    private var disposed = false

    /**
     * Invoked on a background thread after a read recovers from a read failure or
     * changes the cached marks (via delayed retry or external reload). Never called
     * while holding `stateLock` or `storeLock`; listeners should post UI work to the UI thread.
     */
    @Volatile
    var onBackgroundCacheUpdated: (rootDirectory: Path) -> Unit = {}

    open fun ensureRootLoaded(rootDirectory: Path) {
        findOrLoadEntry(rootDirectory)
    }

    fun isRootLoaded(rootDirectory: Path): Boolean {
        return findLoadedEntry(rootDirectory) != null
    }

    fun getMarks(rootDirectory: Path, relativePath: String): List<Mark> {
        val entry = findLoadedEntry(rootDirectory) ?: return emptyList()
        return entry.persistence.getMarksForFile(relativePath)
    }

    fun getTrackedFilePaths(rootDirectory: Path): List<String> {
        val entry = findLoadedEntry(rootDirectory) ?: return emptyList()
        return entry.persistence.listFilePaths()
    }

    /**
     * Re-reads the root's marks file from disk into the cache. Returns true
     * when the cached marks changed; missing files clear the cache, while
     * corrupt files keep the previous cache and rely on delayed retries.
     */
    fun reloadRoot(rootDirectory: Path): Boolean {
        val entry = findOrLoadEntry(rootDirectory) ?: return false
        return entry.persistence.reloadIfExternallyChanged()
    }

    /**
     * Replaces the marks for one file inside a read-modify-write transaction.
     * `mutate` receives the latest marks read from disk; returning an empty
     * list removes the file entry.
     */
    fun updateFileMarks(
        rootDirectory: Path,
        relativePath: String,
        mutate: (List<Mark>) -> List<Mark>,
    ): MarksTransactionStatus {
        val entry = findOrLoadEntry(rootDirectory) ?: return MarksTransactionStatus.FAILED
        return entry.persistence.runTransaction { current ->
            val currentMarks = current.files[relativePath]?.marks ?: emptyList()
            val nextMarks = mutate(currentMarks)
            val files = current.files.toMutableMap()
            if (nextMarks.isEmpty()) {
                files.remove(relativePath)
            } else {
                files[relativePath] = FileMarks(nextMarks.map { it.copy() })
            }
            current.copy(files = files)
        }
    }

    /** Removes the marks entry for a path and for any entries under that directory prefix. */
    fun deleteFileMarks(rootDirectory: Path, relativePath: String): MarksTransactionStatus {
        return deleteFileMarksForPaths(rootDirectory, listOf(relativePath)).status
    }

    /**
     * Removes the marks entries for each path (and any entries under those
     * directory prefixes) in one transaction.
     */
    fun deleteFileMarksForPaths(
        rootDirectory: Path,
        relativePaths: List<String>,
    ): MarksDeletionResult {
        val entry = findOrLoadEntry(rootDirectory)
            ?: return MarksDeletionResult(MarksTransactionStatus.FAILED, 0)
        var removedMarks = 0
        val status = entry.persistence.runTransaction { current ->
            val files = current.files.toMutableMap()
            for (relativePath in relativePaths) {
                removedMarks += removeMarksUnderPath(files, relativePath)
            }
            current.copy(files = files)
        }
        return MarksDeletionResult(status, removedMarks)
    }

    /**
     * Migrates persisted entries for renamed or moved files and directories
     * inside a transaction, mapping nested paths by directory prefix. Renames
     * crossing roots remove entries from the old root and add them to the new
     * root, restoring the old entries when the new root cannot be written.
     */
    fun renamePaths(renames: List<PathRename>) {
        for (rename in renames) {
            if (disposed) {
                return
            }
            migrateSingleRename(rename)
        }
    }

    fun removeRoots(rootDirectories: List<Path>) {
        val removedEntries = mutableListOf<RootEntry>()
        synchronized(storeLock) {
            if (disposed) {
                return
            }
            for (rootDirectory in rootDirectories) {
                val rootKey = cachedRootKey(rootDirectory)
                val entry = entries.remove(rootKey) ?: continue
                entry.disposed = true
                removedEntries.add(entry)
                rootKeys.entries.removeIf { it.value == rootKey }
            }
        }
        for (entry in removedEntries) {
            entry.persistence.dispose()
        }
    }

    fun dispose() {
        val entriesToDispose: List<RootEntry>
        synchronized(storeLock) {
            if (disposed) {
                return
            }
            disposed = true
            entriesToDispose = entries.values.toList()
            for (entry in entriesToDispose) {
                entry.disposed = true
            }
            entries.clear()
            rootKeys.clear()
        }
        for (entry in entriesToDispose) {
            entry.persistence.dispose()
        }
    }

    private fun migrateSingleRename(rename: PathRename) {
        val oldEntry = findOrLoadEntry(rename.oldRootDirectory) ?: return
        val newEntry = findOrLoadEntry(rename.newRootDirectory) ?: return
        if (oldEntry === newEntry && rename.oldRelativePath == rename.newRelativePath) {
            return
        }
        val oldRootKey = cachedRootKey(rename.oldRootDirectory)
        val newRootKey = cachedRootKey(rename.newRootDirectory)

        if (oldEntry === newEntry) {
            oldEntry.persistence.runTransaction { current ->
                current.copy(files = migrateMarksInFiles(current.files, rename.oldRelativePath, rename.newRelativePath))
            }
            return
        }

        val movedEntries = mutableListOf<MovedFileMarks>()
        val removalStatus = oldEntry.persistence.runTransaction { current ->
            val files = current.files.toMutableMap()
            for (key in current.files.keys.toList()) {
                val target = mapRelativePathUnderRename(key, rename.oldRelativePath, rename.newRelativePath)
                    ?: continue
                val fileMarks = files.remove(key) ?: continue
                movedEntries.add(MovedFileMarks(key, target, fileMarks))
            }
            current.copy(files = files)
        }
        if (removalStatus == MarksTransactionStatus.FAILED || movedEntries.isEmpty()) {
            return
        }

        val additionStatus = newEntry.persistence.runTransaction { current ->
            val files = current.files.toMutableMap()
            for (moved in movedEntries) {
                files[moved.targetRelativePath] = moved.fileMarks
            }
            current.copy(files = files)
        }
        if (additionStatus == MarksTransactionStatus.FAILED) {
            logMessage("[store] Failed to write moved marks for $newRootKey/${rename.newRelativePath}; restoring ${rename.oldRelativePath}.")
            val restoreStatus = oldEntry.persistence.runTransaction { current ->
                val files = current.files.toMutableMap()
                for (moved in movedEntries) {
                    files[moved.originalRelativePath] = moved.fileMarks
                }
                current.copy(files = files)
            }
            if (restoreStatus == MarksTransactionStatus.FAILED) {
                logMessage("[store] Failed to restore marks for $oldRootKey/${rename.oldRelativePath} after rename.")
            }
        }
    }

    private fun findLoadedEntry(rootDirectory: Path): RootEntry? {
        if (disposed) {
            return null
        }
        val entry = entries[cachedRootKey(rootDirectory)]
        return entry?.takeIf { it.loaded && !it.disposed }
    }

    private fun findOrLoadEntry(rootDirectory: Path): RootEntry? {
        val entry = entryForLoading(rootDirectory) ?: return null
        entry.ensureLoaded()
        return entry.takeUnless { it.disposed }
    }

    private fun entryForLoading(rootDirectory: Path): RootEntry? {
        synchronized(storeLock) {
            if (disposed) {
                return null
            }
            val rootKey = resolveRootKeyLocked(rootDirectory)
            return entries.getOrPut(rootKey) { createEntry(rootDirectory) }
        }
    }

    private fun createEntry(rootDirectory: Path): RootEntry {
        val directoryPath = rootDirectory.resolve(MARKS_DIRECTORY)
        val persistence = MarksPersistence(
            filePath = directoryPath.resolve("marks.json"),
            directoryPath = directoryPath,
            adapter = storageAdapter,
            logMessage = logMessage,
            retryDelayMilliseconds = retryDelayMilliseconds,
            retryScheduler = retryScheduler,
            onRetryCacheUpdated = { _, _ ->
                onBackgroundCacheUpdated(rootDirectory)
            },
        )
        return RootEntry(persistence)
    }

    private fun rawRootKey(rootDirectory: Path): String {
        return rootDirectory.toAbsolutePath().normalize().toString()
    }

    /** Returns the cached stable key without touching the file system. */
    private fun cachedRootKey(rootDirectory: Path): String {
        val rawKey = rawRootKey(rootDirectory)
        return rootKeys[rawKey] ?: rawKey
    }

    /**
     * Caller must hold [storeLock]. Key resolution happens once per root path:
     * the real path (resolving symlinks and platform case canonicalization) is
     * recorded for both the raw and resolved forms; when the directory is not
     * accessible the normalized absolute path is used as the stable key.
     */
    private fun resolveRootKeyLocked(rootDirectory: Path): String {
        val rawKey = rawRootKey(rootDirectory)
        val cached = rootKeys[rawKey]
        if (cached != null) {
            return cached
        }
        val resolved = try {
            rootDirectory.toAbsolutePath().normalize().toRealPath().toString()
        } catch (_: IOException) {
            rawKey
        }
        rootKeys[rawKey] = resolved
        rootKeys[resolved] = resolved
        return resolved
    }

    private class RootEntry(val persistence: MarksPersistence) {
        private val loadLock = Any()

        @Volatile
        var loaded: Boolean = false

        @Volatile
        var disposed: Boolean = false

        fun ensureLoaded() {
            if (loaded || disposed) {
                return
            }
            synchronized(loadLock) {
                if (loaded || disposed) {
                    return
                }
                persistence.load()
                loaded = true
            }
        }
    }

    private data class MovedFileMarks(
        val originalRelativePath: String,
        val targetRelativePath: String,
        val fileMarks: FileMarks,
    )
}

private fun removeMarksUnderPath(files: MutableMap<String, FileMarks>, relativePath: String): Int {
    var removedMarks = 0
    for (key in files.keys.toList()) {
        if (!isPathAtOrUnder(key, relativePath)) {
            continue
        }
        val entry = files.remove(key)
        if (entry != null) {
            removedMarks += entry.marks.size
        }
    }
    return removedMarks
}

private fun migrateMarksInFiles(
    files: Map<String, FileMarks>,
    oldRelativePath: String,
    newRelativePath: String,
): Map<String, FileMarks> {
    val movedEntries = mutableListOf<Pair<String, FileMarks>>()
    val result = files.toMutableMap()
    for (key in files.keys.toList()) {
        val target = mapRelativePathUnderRename(key, oldRelativePath, newRelativePath) ?: continue
        val entry = result.remove(key) ?: continue
        movedEntries.add(target to entry)
    }
    for ((target, entry) in movedEntries) {
        result[target] = entry
    }
    return result
}
