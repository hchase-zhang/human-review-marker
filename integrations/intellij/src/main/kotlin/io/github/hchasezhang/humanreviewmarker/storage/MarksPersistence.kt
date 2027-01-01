package io.github.hchasezhang.humanreviewmarker.storage

import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
import io.github.hchasezhang.humanreviewmarker.core.createEmptyMarksFile
import io.github.hchasezhang.humanreviewmarker.core.parseMarksFile
import io.github.hchasezhang.humanreviewmarker.core.serializeMarksFile
import java.nio.file.AccessDeniedException
import java.nio.file.Path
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
 * the change to that data, and replaces the file atomically via a temporary
 * file in the same directory. Corrupt or unreadable files are logged and
 * retried later without dropping the cached marks or overwriting the file.
 */
class MarksPersistence(
    private val filePath: Path,
    private val directoryPath: Path,
    private val adapter: MarksStorageAdapter,
    private val logMessage: (String) -> Unit,
    private val retryDelayMilliseconds: Long = DEFAULT_RETRY_DELAY_MILLISECONDS,
    private val retryScheduler: MarksRetryScheduler = DefaultMarksRetryScheduler,
) {
    private val stateLock = ReentrantLock()

    @Volatile
    private var data: MarksFile = createEmptyMarksFile()

    @Volatile
    private var retryFuture: ScheduledFuture<*>? = null

    @Volatile
    private var disposed = false

    private var temporaryFileCounter = 0L

    /** Reads the latest file into the cache; missing files load as empty. */
    fun load() {
        refreshFromDisk()
    }

    /**
     * Re-reads the file into the cache through the same serialized queue as
     * transactions. Returns false when the file is unreadable or corrupt, in
     * which case the previous cache is preserved and a retry is scheduled.
     */
    fun refreshFromDisk(): Boolean {
        return stateLock.withLock { refreshFromDiskNow() }
    }

    /**
     * Re-reads the file after an external change notification. Leaves the cache
     * untouched when the serialized content already matches it, including
     * events triggered by this process's own writes. Returns true only when the
     * cached marks changed.
     */
    fun reloadIfExternallyChanged(): Boolean {
        return stateLock.withLock {
            if (disposed) {
                return@withLock false
            }
            val latest = readDiskFile() ?: return@withLock false
            clearRetryTimer()
            val content = serializeMarksFile(latest)
            if (content == serializeMarksFile(data)) {
                return@withLock false
            }
            data = latest
            true
        }
    }

    fun getMarksForFile(relativePath: String): List<Mark> {
        return data.files[relativePath]?.marks ?: emptyList()
    }

    fun getData(): MarksFile = data

    fun listFilePaths(): List<String> = data.files.keys.toList()

    /**
     * Runs `mutate` against the latest file read from disk, then writes the
     * result atomically unless its serialized form already matches the file.
     * Transactions for this marks file are executed one at a time.
     */
    fun runTransaction(mutate: (MarksFile) -> MarksFile): MarksTransactionStatus {
        return stateLock.withLock { executeTransaction(mutate) }
    }

    fun dispose() {
        stateLock.withLock {
            disposed = true
            clearRetryTimer()
        }
    }

    private fun refreshFromDiskNow(): Boolean {
        if (disposed) {
            return false
        }
        val latest = readDiskFile() ?: return false
        clearRetryTimer()
        data = latest
        return true
    }

    private fun executeTransaction(mutate: (MarksFile) -> MarksFile): MarksTransactionStatus {
        if (disposed) {
            return MarksTransactionStatus.FAILED
        }
        val latest = readDiskFile() ?: return MarksTransactionStatus.FAILED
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

    private fun readDiskFile(): MarksFile? {
        val raw = try {
            adapter.readText(filePath)
        } catch (error: Exception) {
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
            logMessage("[store] Failed to parse $filePath: ${describeError(error)}")
            scheduleRetry()
            null
        }
    }

    private fun writeAtomically(content: String) {
        adapter.ensureDirectory(directoryPath)
        val temporaryPath = filePath.resolveSibling("${filePath.fileName}.${ProcessHandle.current().pid()}-${temporaryFileCounter}.tmp")
        temporaryFileCounter += 1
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
        try {
            adapter.onFileReplaced(filePath)
        } catch (error: Exception) {
            logMessage("[store] Failed to refresh $filePath: ${describeError(error)}")
        }
    }

    private fun renameWithRetry(temporaryPath: Path) {
        var failedAttempts = 0
        while (true) {
            try {
                adapter.rename(temporaryPath, filePath)
                return
            } catch (error: AccessDeniedException) {
                if (failedAttempts >= RENAME_RETRY_DELAYS_MILLISECONDS.size) {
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

    private fun scheduleRetry() {
        if (disposed || retryFuture != null) {
            return
        }
        retryFuture = retryScheduler.schedule(retryDelayMilliseconds) {
            retryFuture = null
            refreshFromDisk()
        }
    }

    private fun clearRetryTimer() {
        retryFuture?.cancel(false)
        retryFuture = null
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
        private val RENAME_RETRY_DELAYS_MILLISECONDS = longArrayOf(25L, 50L, 100L, 200L)
    }
}
