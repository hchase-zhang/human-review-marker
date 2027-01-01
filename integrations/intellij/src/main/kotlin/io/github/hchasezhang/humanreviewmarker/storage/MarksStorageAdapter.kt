package io.github.hchasezhang.humanreviewmarker.storage

import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * File system operations required to persist a marks file atomically.
 * Implementations may refresh host caches through [onFileReplaced].
 */
interface MarksStorageAdapter {
    /** Reads UTF-8 text, or returns null when the file does not exist. */
    fun readText(filePath: Path): String?

    fun ensureDirectory(directoryPath: Path)

    fun writeText(filePath: Path, content: String)

    /** Renames `sourcePath` over `targetPath`, replacing an existing target. */
    fun rename(sourcePath: Path, targetPath: Path)

    fun deleteFileIfExists(filePath: Path)

    /**
     * Called after a marks file was replaced atomically. Host adapters refresh
     * their file caches (for example the IntelliJ VFS) here. The hook runs
     * synchronously while store locks are held, so implementations must not
     * block waiting for another thread such as the UI thread.
     */
    fun onFileReplaced(filePath: Path) {}
}

/** Local file system adapter using UTF-8 and atomic replacement. */
class LocalMarksStorageAdapter : MarksStorageAdapter {
    override fun readText(filePath: Path): String? {
        if (!Files.exists(filePath)) {
            return null
        }
        return try {
            Files.readString(filePath, StandardCharsets.UTF_8)
        } catch (error: NoSuchFileException) {
            null
        }
    }

    override fun ensureDirectory(directoryPath: Path) {
        Files.createDirectories(directoryPath)
    }

    override fun writeText(filePath: Path, content: String) {
        Files.writeString(
            filePath,
            content,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
    }

    override fun rename(sourcePath: Path, targetPath: Path) {
        try {
            Files.move(sourcePath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun deleteFileIfExists(filePath: Path) {
        Files.deleteIfExists(filePath)
    }
}

/** Schedules a delayed retry after unreadable or corrupt marks files. */
fun interface MarksRetryScheduler {
    fun schedule(delayMilliseconds: Long, task: () -> Unit): ScheduledFuture<*>
}

object DefaultMarksRetryScheduler : MarksRetryScheduler {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "human-review-marker-marks-retry").apply { isDaemon = true }
    }

    override fun schedule(delayMilliseconds: Long, task: () -> Unit): ScheduledFuture<*> {
        return executor.schedule(task, delayMilliseconds, TimeUnit.MILLISECONDS)
    }
}
