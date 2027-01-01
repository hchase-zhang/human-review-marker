package io.github.hchasezhang.humanreviewmarker.storage

import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.MARKS_DIRECTORY
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
import io.github.hchasezhang.humanreviewmarker.core.createEmptyMarksFile
import io.github.hchasezhang.humanreviewmarker.core.hashMarkedLines
import io.github.hchasezhang.humanreviewmarker.core.parseMarksFile
import io.github.hchasezhang.humanreviewmarker.core.serializeMarksFile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MarksPersistenceTest {
    @TempDir
    lateinit var tempDirectory: Path

    private val logMessages = Collections.synchronizedList(mutableListOf<String>())
    private val persistentInstances = mutableListOf<MarksPersistence>()

    @AfterEach
    fun disposePersistenceInstances() {
        for (persistence in persistentInstances) {
            persistence.dispose()
        }
    }

    @Test
    fun `loads a missing marks file as empty and writes the first transaction atomically`() {
        val adapter = RecordingAdapter()
        val persistence = createPersistence(adapter = adapter)

        persistence.load()
        assertEquals(createEmptyMarksFile(), persistence.getData())

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertEquals(MarksTransactionStatus.WRITTEN, status)
        val content = Files.readString(marksFilePath())
        assertEquals(createMark("m1"), parseMarksFile(content).files.getValue("src/a.ts").marks.single())
        assertEquals(listOf(marksFilePath()), adapter.replacedFiles)
        val leftoverTempFiles = Files.list(marksDirectoryPath()).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".tmp") }.toList()
        }
        assertTrue(leftoverTempFiles.isEmpty())
    }

    @Test
    fun `returns unchanged without writing when serialized content matches disk`() {
        val persistence = createPersistence()
        persistence.load()
        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }
        assertEquals(MarksTransactionStatus.WRITTEN, status)
        val contentBefore = Files.readString(marksFilePath())

        val unchangedStatus = persistence.runTransaction { current -> current.copy(files = current.files) }

        assertEquals(MarksTransactionStatus.UNCHANGED, unchangedStatus)
        assertEquals(contentBefore, Files.readString(marksFilePath()))
    }

    @Test
    fun `unchanged transaction keeps the parsed disk data and drops empty file entries from the cache`() {
        val persistence = createPersistence()
        persistence.load()
        persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/empty.ts" to FileMarks(emptyList())))
        }

        assertEquals(MarksTransactionStatus.UNCHANGED, status)
        assertEquals(listOf("src/a.ts"), persistence.listFilePaths())
    }

    @Test
    fun `refresh hook failures are logged without failing a completed write`() {
        val adapter = object : MarksStorageAdapter by LocalMarksStorageAdapter() {
            override fun onFileReplaced(filePath: Path) {
                throw IOException("refresh failed")
            }
        }
        val persistence = createPersistence(adapter = adapter)

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertEquals(MarksTransactionStatus.WRITTEN, status)
        assertEquals(listOf("m1"), persistence.getMarksForFile("src/a.ts").map { it.id })
        assertEquals(listOf("m1"), parseMarksFile(Files.readString(marksFilePath())).files.getValue("src/a.ts").marks.map { it.id })
        assertTrue(logMessages.any { it.contains("Failed to refresh") })
    }

    @Test
    fun `logs corrupt files, keeps the previous cache, and does not overwrite the file`() {
        val persistence = createPersistence()
        persistence.load()
        persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }
        Files.writeString(marksFilePath(), "{ not json", StandardCharsets.UTF_8)

        val reloaded = persistence.reloadIfExternallyChanged()

        assertFalse(reloaded)
        assertEquals(listOf("m1"), persistence.getMarksForFile("src/a.ts").map { it.id })
        assertEquals("{ not json", Files.readString(marksFilePath()))
        assertTrue(logMessages.any { it.contains("Failed to parse") })
    }

    @Test
    fun `reload returns true only when external content changes the cache`() {
        val persistence = createPersistence()
        persistence.load()
        persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertFalse(persistence.reloadIfExternallyChanged())

        val externalMark = createMark("external", startLine = 1, endLine = 1)
        Files.writeString(
            marksFilePath(),
            """{"version":1,"files":{"src/a.ts":{"marks":[${markJson(externalMark)}]}}}""",
            StandardCharsets.UTF_8,
        )

        assertTrue(persistence.reloadIfExternallyChanged())
        assertEquals(listOf("external"), persistence.getMarksForFile("src/a.ts").map { it.id })
        assertFalse(persistence.reloadIfExternallyChanged())
    }

    @Test
    fun `failing rename cleans up the temporary file and keeps the cache at the latest disk state`() {
        val failingAdapter = object : MarksStorageAdapter by LocalMarksStorageAdapter() {
            override fun rename(sourcePath: Path, targetPath: Path) {
                throw IOException("rename failed")
            }
        }
        val persistence = createPersistence(adapter = failingAdapter)

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertEquals(MarksTransactionStatus.FAILED, status)
        assertFalse(Files.exists(marksFilePath()))
        val leftoverTempFiles = Files.list(marksDirectoryPath()).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".tmp") }.toList()
        }
        assertTrue(leftoverTempFiles.isEmpty())
        assertTrue(logMessages.any { it.contains("Failed to write") })
        assertTrue(persistence.getData().files.isEmpty())
    }

    @Test
    fun `retries rename after a transient access denied error`() {
        val localAdapter = LocalMarksStorageAdapter()
        var renameAttempts = 0
        val retryingAdapter = object : MarksStorageAdapter by localAdapter {
            override fun rename(sourcePath: Path, targetPath: Path) {
                renameAttempts += 1
                if (renameAttempts == 1) {
                    throw AccessDeniedException(targetPath.toString())
                }
                localAdapter.rename(sourcePath, targetPath)
            }
        }
        val persistence = createPersistence(adapter = retryingAdapter)

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertEquals(MarksTransactionStatus.WRITTEN, status)
        assertEquals(2, renameAttempts)
        assertEquals(listOf("m1"), persistence.getMarksForFile("src/a.ts").map { it.id })
        assertTrue(logMessages.none { it.contains("Failed to write") })
    }

    @Test
    fun `failing mutate returns failed and preserves the on-disk marks file`() {
        val persistence = createPersistence()
        persistence.load()
        persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }
        val contentBefore = Files.readString(marksFilePath())

        val status = persistence.runTransaction { throw IllegalStateException("mutate failed") }

        assertEquals(MarksTransactionStatus.FAILED, status)
        assertEquals(contentBefore, Files.readString(marksFilePath()))
        assertEquals(listOf("m1"), persistence.getMarksForFile("src/a.ts").map { it.id })
        assertTrue(logMessages.any { it.contains("Failed to apply marks transaction") })
    }

    @Test
    fun `serializes concurrent transactions without dropping entries`() {
        val persistence = createPersistence()
        persistence.load()
        val workerCount = 12
        val executor = Executors.newFixedThreadPool(6)
        val startGate = CountDownLatch(1)
        try {
            val futures = (0 until workerCount).map { index ->
                executor.submit<MarksTransactionStatus> {
                    startGate.await()
                    persistence.runTransaction { current ->
                        current.copy(
                            files = current.files + ("src/file-$index.ts" to FileMarks(
                                listOf(createMark("id-$index", idSuffix = index)),
                            )),
                        )
                    }
                }
            }
            startGate.countDown()
            val statuses = futures.map { it.get(30, TimeUnit.SECONDS) }

            assertTrue(statuses.all { it == MarksTransactionStatus.WRITTEN })
            val parsed = parseMarksFile(Files.readString(marksFilePath()))
            assertEquals(workerCount, parsed.files.size)
            for (index in 0 until workerCount) {
                assertEquals("id-$index", parsed.files.getValue("src/file-$index.ts").marks.single().id)
            }
            assertEquals(workerCount, persistence.listFilePaths().size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `retries a corrupt file later and loads it once repaired`() {
        Files.createDirectories(marksDirectoryPath())
        Files.writeString(marksFilePath(), "{ not json", StandardCharsets.UTF_8)
        val executor = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "test-retry-scheduler").apply { isDaemon = true }
        }
        val persistence = createPersistence(
            retryScheduler = MarksRetryScheduler { delayMilliseconds, task ->
                executor.schedule(task, delayMilliseconds, TimeUnit.MILLISECONDS)
            },
            retryDelayMilliseconds = 80L,
        )

        persistence.load()
        assertTrue(persistence.getData().files.isEmpty())
        val repairedMark = createMark("repaired")
        Files.writeString(
            marksFilePath(),
            """{"version":1,"files":{"src/a.ts":{"marks":[${markJson(repairedMark)}]}}}""",
            StandardCharsets.UTF_8,
        )

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (persistence.getMarksForFile("src/a.ts").isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(listOf("repaired"), persistence.getMarksForFile("src/a.ts").map { it.id })
        executor.shutdownNow()
    }

    private fun createPersistence(
        adapter: MarksStorageAdapter = LocalMarksStorageAdapter(),
        retryScheduler: MarksRetryScheduler = DefaultMarksRetryScheduler,
        retryDelayMilliseconds: Long = 10_000L,
        onRetryCacheUpdated: (cacheChanged: Boolean, recoveredFromFailure: Boolean) -> Unit = { _, _ -> },
    ): MarksPersistence {
        val persistence = MarksPersistence(
            filePath = marksFilePath(),
            directoryPath = marksDirectoryPath(),
            adapter = adapter,
            logMessage = { message -> logMessages.add(message) },
            retryDelayMilliseconds = retryDelayMilliseconds,
            retryScheduler = retryScheduler,
            onRetryCacheUpdated = onRetryCacheUpdated,
        )
        persistentInstances.add(persistence)
        return persistence
    }

    private fun marksFilePath(): Path = tempDirectory.resolve(MARKS_DIRECTORY).resolve("marks.json")

    private fun marksDirectoryPath(): Path = tempDirectory.resolve(MARKS_DIRECTORY)

    private fun createMark(
        id: String,
        startLine: Int = 0,
        endLine: Int = 0,
        idSuffix: Int = 0,
    ): Mark {
        return Mark(
            id = id,
            startLine = startLine,
            endLine = endLine,
            state = MarkState.REVIEWED,
            textHash = validHash(idSuffix),
            markedAt = "2026-10-24T10:00:00Z",
        )
    }

    private fun validHash(idSuffix: Int): String {
        return hashMarkedLines(listOf("alpha-$idSuffix", "beta-$idSuffix"), 0, 0)
    }

    private fun markJson(mark: Mark): String {
        return """{"id":"${mark.id}","startLine":${mark.startLine},"endLine":${mark.endLine},"state":"${mark.state.value}","textHash":"${mark.textHash}","markedAt":"${mark.markedAt}"}"""
    }

    private class RecordingAdapter : MarksStorageAdapter by LocalMarksStorageAdapter() {
        val replacedFiles = CopyOnWriteArrayList<Path>()

        override fun onFileReplaced(filePath: Path) {
            replacedFiles.add(filePath)
        }
    }

    @Test
    fun `retries sharing violation FileSystemException with localized reason`() {
        val localAdapter = LocalMarksStorageAdapter()
        var renameAttempts = 0
        val retryingAdapter = object : MarksStorageAdapter by localAdapter {
            override fun rename(sourcePath: Path, targetPath: Path) {
                renameAttempts += 1
                if (renameAttempts == 1) {
                    throw FileSystemException(
                        targetPath.toString(),
                        null,
                        "另一个程序正在使用此文件，进程无法访问。",
                    )
                }
                localAdapter.rename(sourcePath, targetPath)
            }
        }
        val persistence = createPersistence(adapter = retryingAdapter)

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertEquals(MarksTransactionStatus.WRITTEN, status)
        assertEquals(2, renameAttempts)
        assertEquals(listOf("m1"), parseMarksFile(Files.readString(marksFilePath())).files.getValue("src/a.ts").marks.map { it.id })
    }

    @Test
    fun `non sharing FileSystemException is not blindly retried`() {
        var renameAttempts = 0
        val failingAdapter = object : MarksStorageAdapter by LocalMarksStorageAdapter() {
            override fun rename(sourcePath: Path, targetPath: Path) {
                renameAttempts += 1
                throw FileSystemException(targetPath.toString(), null, "Invalid argument")
            }
        }
        val persistence = createPersistence(adapter = failingAdapter)

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertEquals(MarksTransactionStatus.FAILED, status)
        assertEquals(1, renameAttempts)
        assertFalse(Files.exists(marksFilePath()))
        val leftoverTempFiles = Files.list(marksDirectoryPath()).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".tmp") }.toList()
        }
        assertTrue(leftoverTempFiles.isEmpty())
    }

    @Test
    fun `background retry timer updates cache and notifies callback for changes and failure recovery`() {
        val manualScheduler = ManualMarksRetryScheduler()
        val callbacks = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        try {
            val persistence = createPersistence(
                retryScheduler = manualScheduler,
                retryDelayMilliseconds = 50L,
                onRetryCacheUpdated = { changed, recovered ->
                    callbacks.add(changed to recovered)
                },
            )
            persistence.load()
            persistence.runTransaction { current ->
                current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
            }

            Files.writeString(marksFilePath(), "{ broken", StandardCharsets.UTF_8)
            assertFalse(persistence.reloadIfExternallyChanged())
            assertEquals(1, manualScheduler.pendingCount())

            val repairedFile = MarksFile(
                files = mapOf("src/a.ts" to FileMarks(listOf(createMark("repaired")))),
            )
            Files.writeString(marksFilePath(), serializeMarksFile(repairedFile), StandardCharsets.UTF_8)
            assertTrue(manualScheduler.runNext())

            assertEquals(listOf(true to true), callbacks.toList())
            assertEquals(listOf("repaired"), persistence.getMarksForFile("src/a.ts").map { it.id })
            assertFalse(persistence.reloadIfExternallyChanged())
            assertEquals(0, manualScheduler.pendingCount())

            Files.writeString(marksFilePath(), "{ broken again", StandardCharsets.UTF_8)
            assertFalse(persistence.reloadIfExternallyChanged())
            assertEquals(1, manualScheduler.pendingCount())
            Files.writeString(marksFilePath(), serializeMarksFile(persistence.getData()), StandardCharsets.UTF_8)

            assertTrue(manualScheduler.runNext())
            assertEquals(listOf(true to true, false to true), callbacks.toList())
            assertEquals(0, manualScheduler.pendingCount())
        } finally {
            manualScheduler.shutdown()
        }
    }

    @Test
    fun `sharing keyword in file path alone does not trigger rename retries`() {
        var renameAttempts = 0
        val failingAdapter = object : MarksStorageAdapter by LocalMarksStorageAdapter() {
            override fun rename(sourcePath: Path, targetPath: Path) {
                renameAttempts += 1
                throw FileSystemException("D:/locked-sharing-dir/marks.json", null, "Invalid argument")
            }
        }
        val persistence = createPersistence(adapter = failingAdapter)

        val status = persistence.runTransaction { current ->
            current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
        }

        assertEquals(MarksTransactionStatus.FAILED, status)
        assertEquals(1, renameAttempts)
    }

    @Test
    fun `external reload recovering with unchanged content still notifies recovery and cancels stale retry`() {
        val manualScheduler = ManualMarksRetryScheduler()
        val callbacks = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        val failReads = AtomicBoolean(false)
        val localAdapter = LocalMarksStorageAdapter()
        val adapter = object : MarksStorageAdapter by localAdapter {
            override fun readText(filePath: Path): String? {
                if (failReads.get()) {
                    throw AccessDeniedException(filePath.toString())
                }
                return localAdapter.readText(filePath)
            }
        }
        try {
            val persistence = createPersistence(
                adapter = adapter,
                retryScheduler = manualScheduler,
                retryDelayMilliseconds = 50L,
                onRetryCacheUpdated = { changed, recovered ->
                    callbacks.add(changed to recovered)
                },
            )
            Files.createDirectories(marksDirectoryPath())
            Files.writeString(
                marksFilePath(),
                serializeMarksFile(MarksFile(files = mapOf("src/a.ts" to FileMarks(listOf(createMark("m1")))))),
                StandardCharsets.UTF_8,
            )
            persistence.load()
            assertEquals(listOf("m1"), persistence.getMarksForFile("src/a.ts").map { it.id })

            // Only reads fail temporarily (for example a file lock); content itself never changes.
            failReads.set(true)
            assertFalse(persistence.reloadIfExternallyChanged())
            assertEquals(1, manualScheduler.pendingCount())
            assertTrue(callbacks.isEmpty())

            failReads.set(false)
            assertFalse(persistence.reloadIfExternallyChanged())
            assertEquals(listOf(false to true), callbacks.toList())

            // The previously scheduled timer was cancelled and must not fire again.
            assertTrue(manualScheduler.runNext())
            assertEquals(listOf(false to true), callbacks.toList())
            assertEquals(0, manualScheduler.pendingCount())
        } finally {
            manualScheduler.shutdown()
        }
    }

    @Test
    fun `dispose returns without waiting for a blocked write transaction`() {
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val blockWrites = AtomicBoolean(false)
        val localDelegate = LocalMarksStorageAdapter()
        val adapter = object : MarksStorageAdapter by localDelegate {
            override fun writeText(filePath: Path, content: String) {
                if (blockWrites.compareAndSet(true, false)) {
                    writeEntered.countDown()
                    releaseWrite.await(15, TimeUnit.SECONDS)
                }
                localDelegate.writeText(filePath, content)
            }
        }
        val persistence = createPersistence(adapter = adapter)
        val executor = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "persistence-block-test").apply { isDaemon = true }
        }
        try {
            blockWrites.set(true)
            val transactionFuture = executor.submit<MarksTransactionStatus> {
                persistence.runTransaction { current ->
                    current.copy(files = current.files + ("src/a.ts" to FileMarks(listOf(createMark("m1")))))
                }
            }
            assertTrue(writeEntered.await(5, TimeUnit.SECONDS))

            val disposeFuture = executor.submit<Boolean> {
                persistence.dispose()
                true
            }
            assertEquals(true, disposeFuture.get(1, TimeUnit.SECONDS))

            releaseWrite.countDown()
            transactionFuture.get(5, TimeUnit.SECONDS)
        } finally {
            releaseWrite.countDown()
            executor.shutdownNow()
        }
    }
}

internal class ManualMarksRetryScheduler : MarksRetryScheduler {
    private data class ScheduledTask(
        val task: () -> Unit,
        val handle: ScheduledFuture<*>,
    )

    private val tasks = CopyOnWriteArrayList<ScheduledTask>()
    private val futureExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "manual-marks-retry-future").apply { isDaemon = true }
    }

    override fun schedule(delayMilliseconds: Long, task: () -> Unit): ScheduledFuture<*> {
        val handle = futureExecutor.schedule({}, 1, TimeUnit.DAYS)
        tasks.add(ScheduledTask(task, handle))
        return handle
    }

    fun pendingCount(): Int = tasks.size

    fun runNext(): Boolean {
        if (tasks.isEmpty()) {
            return false
        }
        val next = tasks.removeAt(0)
        next.task.invoke()
        return true
    }

    fun shutdown() {
        tasks.forEach { it.handle.cancel(false) }
        tasks.clear()
        futureExecutor.shutdownNow()
    }
}
