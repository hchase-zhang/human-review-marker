package io.github.hchasezhang.humanreviewmarker.storage

import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
import io.github.hchasezhang.humanreviewmarker.core.createEmptyMarksFile
import io.github.hchasezhang.humanreviewmarker.core.parseMarksFile
import io.github.hchasezhang.humanreviewmarker.core.serializeMarksFile
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class MarksTransactionStatus {
    WRITTEN,
    UNCHANGED,
    FAILED,
}

/**
 * Persists a single marks.json through serialized read-modify-write
 * transactions. Every transaction re-reads the latest file from disk, applies
 * the change to that data, and replaces the file atomically via a unique
 * temporary file in the same directory. Corrupt or unreadable files are logged
 * and retried later without dropping the cached marks or overwriting the file.
 *
 * Lock order is always `stateLock` then `retryLock`; callbacks and host file
 * refresh hooks run after releasing both locks.
 */
class MarksPersistence(
    private val filePath: Path,
    private val directoryPath: Path,
    private val adapter: MarksStorageAdapter,
    private val logMessage: (String) -> Unit,
    private val retryDelayMilliseconds: Long = DEFAULT_RETRY_DELAY_MILLISECONDS,
    private val retryScheduler: MarksRetryScheduler = DefaultMarksRetryScheduler,
    private val onRetryCacheUpdated: (cacheChanged: Boolean, recoveredFromFailure: Boolean) -> Unit = { _, _ -> },
) {
    private val stateLock = ReentrantLock()
    private val retryLock = Any()

    @Volatile
    private var data: MarksFile = createEmptyMarksFile()

    // Both fields below are guarded by retryLock.
    private var retryFuture: ScheduledFuture<*>? = null
    private var retryGeneration = 0L

    // Guarded by stateLock; true after a failed disk read until a successful read clears it.
    private var hadReadFailure = false

    @Volatile
    private var disposed = false

    /** Reads the latest file into the cache; missing files load as empty. */
    fun load() {
        refreshFromDisk()
    }

    /**
     * Re-reads the file into the cache through the same serialized lock as
     * transactions. Returns false when the file is unreadable or corrupt, in
     * which case the previous cache is preserved and a retry is scheduled.
     */
    fun refreshFromDisk(): Boolean {
        return stateLock.withLock { refreshFromDiskNow().succeeded }
    }

    /**
     * Re-reads the file after an external change notification. Leaves the cache
     * untouched when the serialized content already matches it, including
     * events triggered by this process's own writes. Returns true only when the
     * cached marks changed.
     */
    fun reloadIfExternallyChanged(): Boolean {
        var recoveredFromFailure = false
        val changed = stateLock.withLock {
            if (disposed) {
                return@withLock false
            }
            val latest = readDiskFile() ?: return@withLock false
            recoveredFromFailure = hadReadFailure
            hadReadFailure = false
            clearRetryTimer()
            val content = serializeMarksFile(latest)
            if (content == serializeMarksFile(data)) {
                false
            } else {
                data = latest
                true
            }
        }
        // A file that only failed to be read (for example briefly locked) can recover with
        // identical content; notify listeners so pending commit retries are still accelerated.
        if (recoveredFromFailure && !disposed) {
            onRetryCacheUpdated(changed, true)
        }
        return changed
    }

    fun getMarksForFile(relativePath: String): List<Mark> {
        return data.files[relativePath]?.marks ?: emptyList()
    }

    fun getData(): MarksFile = data

    fun listFilePaths(): List<String> = data.files.keys.toList()

    /**
     * Runs `mutate` against the latest file read from disk, then writes the
     * result atomically unless its serialized form already matches the file.
     * Transactions for this marks file are serialized by `stateLock`; the host
     * refresh hook runs after releasing `stateLock`.
     */
    fun runTransaction(mutate: (MarksFile) -> MarksFile): MarksTransactionStatus {
        val status = stateLock.withLock { executeTransaction(mutate) }
        if (status == MarksTransactionStatus.WRITTEN) {
            try {
                adapter.onFileReplaced(filePath)
            } catch (error: Exception) {
                logMessage("[store] Failed to refresh $filePath: ${describeError(error)}")
            }
        }
        return status
    }

    /**
     * Marks this persistence disposed and cancels scheduled retries without
     * waiting for an in-flight disk transaction on `stateLock`, so disposing on
     * the EDT never blocks behind background IO. An already running transaction
     * finishes its atomic rename; subsequent transactions see `disposed`.
     */
    fun dispose() {
        disposed = true
        synchronized(retryLock) {
            retryGeneration += 1
            retryFuture?.cancel(false)
            retryFuture = null
        }
    }

    private data class CacheRefreshResult(
        val succeeded: Boolean,
        val cacheChanged: Boolean,
        val recoveredFromFailure: Boolean,
    )

    /** Caller must hold `stateLock`. */
    private fun refreshFromDiskNow(): CacheRefreshResult {
        if (disposed) {
            return CacheRefreshResult(succeeded = false, cacheChanged = false, recoveredFromFailure = false)
        }
        val recoveredFromFailure = hadReadFailure
        val latest = readDiskFile()
            ?: return CacheRefreshResult(succeeded = false, cacheChanged = false, recoveredFromFailure = false)
        if (disposed) {
            return CacheRefreshResult(succeeded = false, cacheChanged = false, recoveredFromFailure = false)
        }
        hadReadFailure = false
        clearRetryTimer()
        val cacheChanged = serializeMarksFile(latest) != serializeMarksFile(data)
        data = latest
        return CacheRefreshResult(
            succeeded = true,
            cacheChanged = cacheChanged,
            recoveredFromFailure = recoveredFromFailure,
        )
    }

    /** Caller must hold `stateLock`. */
    private fun executeTransaction(mutate: (MarksFile) -> MarksFile): MarksTransactionStatus {
        if (disposed) {
            return MarksTransactionStatus.FAILED
        }
        val latest = readDiskFile() ?: return MarksTransactionStatus.FAILED
        hadReadFailure = false
        clearRetryTimer()
        val latestContent = serializeMarksFile(latest)
        val next = try {
            mutate(cloneMarksFile(latest))
        } catch (error: Exception) {
            logMessage("[store] Failed to apply marks transaction for $filePath: ${describeError(error)}")
            data = latest
            return MarksTransactionStatus.FAILED
        }

        val content = serializeMarksFile(next)
        if (content == latestContent) {
            // The cache mirrors the on-disk file, so keep the parsed latest data
            // rather than a mutation that serializes identically (for example a
            // result containing empty file entries).
            data = latest
            return MarksTransactionStatus.UNCHANGED
        }

        try {
            writeAtomically(content)
        } catch (error: Exception) {
            logMessage("[store] Failed to write $filePath: ${describeError(error)}")
            data = latest
            return MarksTransactionStatus.FAILED
        }
        data = next
        return MarksTransactionStatus.WRITTEN
    }

    /** Caller must hold `stateLock`. */
    private fun readDiskFile(): MarksFile? {
        val raw = try {
            adapter.readText(filePath)
        } catch (error: Exception) {
            hadReadFailure = true
            logMessage("[store] Failed to read $filePath: ${describeError(error)}")
            scheduleRetry()
            return null
        }
        if (raw == null) {
            return createEmptyMarksFile()
        }
        return try {
            parseMarksFile(raw)
        } catch (error: Exception) {
            hadReadFailure = true
            logMessage("[store] Failed to parse $filePath: ${describeError(error)}")
            scheduleRetry()
            null
        }
    }

    private fun writeAtomically(content: String) {
        adapter.ensureDirectory(directoryPath)
        val temporaryPath = filePath.resolveSibling(
            "${filePath.fileName}.${ProcessHandle.current().pid()}-${UUID.randomUUID()}.tmp",
        )
        try {
            adapter.writeText(temporaryPath, content)
            renameWithRetry(temporaryPath)
        } catch (error: Exception) {
            try {
                adapter.deleteFileIfExists(temporaryPath)
            } catch (_: Exception) {
                // The original write error is more relevant than cleanup failure.
            }
            throw error
        }
    }

    private fun renameWithRetry(temporaryPath: Path) {
        var failedAttempts = 0
        while (true) {
            try {
                adapter.rename(temporaryPath, filePath)
                return
            } catch (error: FileSystemException) {
                if (!isRetryableRenameFailure(error) ||
                    failedAttempts >= RENAME_RETRY_DELAYS_MILLISECONDS.size
                ) {
                    throw error
                }
                val delayMilliseconds = RENAME_RETRY_DELAYS_MILLISECONDS[failedAttempts]
                failedAttempts += 1
                try {
                    Thread.sleep(delayMilliseconds)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw error
                }
            }
        }
    }

    private fun isRetryableRenameFailure(error: FileSystemException): Boolean {
        if (error is AccessDeniedException) {
            return true
        }
        // Match only `reason`, not `message`, which includes the file path and can contain
        // words like "locked" or "sharing" from directory names.
        val reason = error.reason.orEmpty().lowercase()
        return SHARING_VIOLATION_MARKERS.any { marker -> reason.contains(marker) }
    }

    /** Caller must hold `stateLock`; `retryLock` may be acquired inside it. */
    private fun scheduleRetry() {
        synchronized(retryLock) {
            if (disposed || retryFuture != null) {
                return
            }
            retryGeneration += 1
            val generation = retryGeneration
            val future = retryScheduler.schedule(retryDelayMilliseconds) {
                runScheduledRetry(generation)
            }
            if (disposed || retryGeneration != generation) {
                future.cancel(false)
            } else {
                retryFuture = future
            }
        }
    }

    private fun runScheduledRetry(generation: Long) {
        val shouldRun = synchronized(retryLock) {
            if (disposed || retryGeneration != generation) {
                false
            } else {
                retryFuture = null
                retryGeneration += 1
                true
            }
        }
        if (!shouldRun) {
            return
        }
        val outcome = stateLock.withLock { refreshFromDiskNow() }
        if (
            !disposed &&
            outcome.succeeded &&
            (outcome.cacheChanged || outcome.recoveredFromFailure)
        ) {
            onRetryCacheUpdated(outcome.cacheChanged, outcome.recoveredFromFailure)
        }
    }

    private fun clearRetryTimer() {
        synchronized(retryLock) {
            retryGeneration += 1
            retryFuture?.cancel(false)
            retryFuture = null
        }
    }

    private fun describeError(error: Throwable): String {
        return error.message ?: error.javaClass.name
    }

    private fun cloneMarksFile(file: MarksFile): MarksFile {
        val files = linkedMapOf<String, FileMarks>()
        for ((relativePath, entry) in file.files) {
            files[relativePath] = FileMarks(entry.marks.map { it.copy() })
        }
        return MarksFile(version = file.version, files = files)
    }

    companion object {
        const val DEFAULT_RETRY_DELAY_MILLISECONDS = 2000L
        private val RENAME_RETRY_DELAYS_MILLISECONDS = longArrayOf(25L, 50L, 100L, 200L, 300L)
        private val SHARING_VIOLATION_MARKERS = listOf(
            "being used",
            "in use",
            "sharing violation",
            "sharing",
            "locked",
            "另一个程序正在使用",
            "正在使用此文件",
            "正由另一进程使用",
            "进程无法访问",
            "文件被占用",
        )
    }
}
