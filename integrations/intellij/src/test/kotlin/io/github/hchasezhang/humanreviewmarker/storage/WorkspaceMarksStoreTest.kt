package io.github.hchasezhang.humanreviewmarker.storage

import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.MARKS_DIRECTORY
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Comparator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WorkspaceMarksStoreTest {
    @TempDir
    lateinit var tempDirectory: Path

    private val logMessages = Collections.synchronizedList(mutableListOf<String>())
    private val createdStores = mutableListOf<WorkspaceMarksStore>()

    @AfterEach
    fun disposeStores() {
        for (store in createdStores) {
            store.dispose()
        }
    }

    @Test
    fun `writes marks for a file and loads them back from a new store`() {
        val root = createRootDirectory("root")
        val store = createStore()

        store.ensureRootLoaded(root)
        assertTrue(store.isRootLoaded(root))
        assertTrue(store.getMarks(root, "src/a.ts").isEmpty())

        val status = store.updateFileMarks(root, "src/a.ts") { listOf(createMark("m1")) }

        assertEquals(MarksTransactionStatus.WRITTEN, status)
        assertEquals(listOf("m1"), store.getMarks(root, "src/a.ts").map { it.id })
        assertEquals(listOf("src/a.ts"), store.getTrackedFilePaths(root))
        assertTrue(Files.exists(marksFilePath(root)))

        val secondStore = createStore()
        secondStore.ensureRootLoaded(root)
        assertEquals(listOf("m1"), secondStore.getMarks(root, "src/a.ts").map { it.id })
    }

    @Test
    fun `returning no marks removes the file entry and omits it from serialized output`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.updateFileMarks(root, "src/a.ts") { listOf(createMark("m1")) }

        val status = store.updateFileMarks(root, "src/a.ts") { emptyList() }

        assertEquals(MarksTransactionStatus.WRITTEN, status)
        assertTrue(store.getMarks(root, "src/a.ts").isEmpty())
        assertTrue(store.getTrackedFilePaths(root).isEmpty())
        assertEquals(MarksFile(files = emptyMap()), parseMarksFile(Files.readString(marksFilePath(root))))
    }

    @Test
    fun `deleteFileMarksForPaths removes nested entries but not sibling prefixes`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.updateFileMarks(root, "src/dir/a.ts") { listOf(createMark("a")) }
        store.updateFileMarks(root, "src/dir/nested/b.ts") { listOf(createMark("b")) }
        store.updateFileMarks(root, "src/dir2/c.ts") { listOf(createMark("c")) }

        val result = store.deleteFileMarksForPaths(root, listOf("src/dir"))

        assertEquals(MarksTransactionStatus.WRITTEN, result.status)
        assertEquals(2, result.removedMarks)
        assertTrue(store.getMarks(root, "src/dir/a.ts").isEmpty())
        assertTrue(store.getMarks(root, "src/dir/nested/b.ts").isEmpty())
        assertEquals(listOf("c"), store.getMarks(root, "src/dir2/c.ts").map { it.id })
        assertEquals(listOf("src/dir2/c.ts"), store.getTrackedFilePaths(root))
    }

    @Test
    fun `reloadRoot reflects external changes once and ignores own writes`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.ensureRootLoaded(root)
        store.updateFileMarks(root, "src/a.ts") { listOf(createMark("m1")) }

        assertFalse(store.reloadRoot(root))

        val externalMark = createMark("external")
        val externalFile = MarksFile(
            files = mapOf(
                "src/a.ts" to FileMarks(listOf(externalMark)),
                "src/b.ts" to FileMarks(listOf(createMark("extra"))),
            ),
        )
        Files.writeString(
            marksFilePath(root),
            serializeMarksFile(externalFile),
            StandardCharsets.UTF_8,
        )

        assertTrue(store.reloadRoot(root))
        assertEquals(listOf("external"), store.getMarks(root, "src/a.ts").map { it.id })
        assertEquals(listOf("extra"), store.getMarks(root, "src/b.ts").map { it.id })
        assertFalse(store.reloadRoot(root))
    }

    @Test
    fun `renamePaths migrates nested entries inside a root and keeps sibling prefixes`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.updateFileMarks(root, "src/dir/x.ts") { listOf(createMark("x")) }
        store.updateFileMarks(root, "src/dir/nested/y.ts") { listOf(createMark("y")) }
        store.updateFileMarks(root, "src/dir2/z.ts") { listOf(createMark("z")) }

        store.renamePaths(listOf(PathRename(root, "src/dir", root, "src/renamed")))

        assertTrue(store.getMarks(root, "src/dir/x.ts").isEmpty())
        assertTrue(store.getMarks(root, "src/dir/nested/y.ts").isEmpty())
        assertEquals(listOf("x"), store.getMarks(root, "src/renamed/x.ts").map { it.id })
        assertEquals(listOf("y"), store.getMarks(root, "src/renamed/nested/y.ts").map { it.id })
        assertEquals(listOf("z"), store.getMarks(root, "src/dir2/z.ts").map { it.id })
    }

    @Test
    fun `renamePaths moves entries across roots`() {
        val oldRoot = createRootDirectory("old-root")
        val newRoot = createRootDirectory("new-root")
        val store = createStore()
        store.updateFileMarks(oldRoot, "src/a.ts") { listOf(createMark("m1")) }
        store.ensureRootLoaded(newRoot)

        store.renamePaths(listOf(PathRename(oldRoot, "src/a.ts", newRoot, "moved/a.ts")))

        assertTrue(store.getMarks(oldRoot, "src/a.ts").isEmpty())
        assertTrue(store.getTrackedFilePaths(oldRoot).isEmpty())
        assertEquals(listOf("m1"), store.getMarks(newRoot, "moved/a.ts").map { it.id })
        assertEquals(listOf("m1"), parseMarksFile(Files.readString(marksFilePath(newRoot))).files.getValue("moved/a.ts").marks.map { it.id })
    }

    @Test
    fun `cross-root rename restores old entries when the new root cannot be written`() {
        val oldRoot = createRootDirectory("old-root")
        val newRoot = createRootDirectory("new-root")
        val adapter = FailingWriteAdapter()
        val store = createStore(adapter)
        store.updateFileMarks(oldRoot, "src/a.ts") { listOf(createMark("m1")) }
        store.ensureRootLoaded(newRoot)
        adapter.failingWriteRoot = newRoot

        store.renamePaths(listOf(PathRename(oldRoot, "src/a.ts", newRoot, "moved/a.ts")))

        assertTrue(store.getMarks(newRoot, "moved/a.ts").isEmpty())
        assertEquals(listOf("m1"), store.getMarks(oldRoot, "src/a.ts").map { it.id })
        assertEquals(listOf("m1"), parseMarksFile(Files.readString(marksFilePath(oldRoot))).files.getValue("src/a.ts").marks.map { it.id })
        assertTrue(logMessages.any { it.contains("Failed to write moved marks") })
    }

    @Test
    fun `serializes concurrent updates for the same root without losing files`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.ensureRootLoaded(root)
        val workerCount = 8
        val executor = Executors.newFixedThreadPool(4)
        val startGate = CountDownLatch(1)
        try {
            val futures = (0 until workerCount).map { index ->
                executor.submit<MarksTransactionStatus> {
                    startGate.await()
                    store.updateFileMarks(root, "src/file-$index.ts") { listOf(createMark("id-$index", index)) }
                }
            }
            startGate.countDown()
            val statuses = futures.map { it.get(30, TimeUnit.SECONDS) }

            assertTrue(statuses.all { it == MarksTransactionStatus.WRITTEN })
            val parsed = parseMarksFile(Files.readString(marksFilePath(root)))
            assertEquals(workerCount, parsed.files.size)
            assertEquals(workerCount, store.getTrackedFilePaths(root).size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `updateFileMarks merges with external disk changes instead of overwriting with a stale snapshot`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.ensureRootLoaded(root)
        store.updateFileMarks(root, "src/local.ts") { listOf(createMark("local-before")) }

        val externalFile = MarksFile(
            files = mapOf(
                "src/local.ts" to FileMarks(listOf(createMark("local-before"))),
                "src/external.ts" to FileMarks(listOf(createMark("external"))),
            ),
        )
        Files.writeString(marksFilePath(root), serializeMarksFile(externalFile), StandardCharsets.UTF_8)

        val status = store.updateFileMarks(root, "src/added-locally.ts") { listOf(createMark("local-added")) }

        assertEquals(MarksTransactionStatus.WRITTEN, status)
        val parsed = parseMarksFile(Files.readString(marksFilePath(root)))
        assertEquals(
            listOf("src/added-locally.ts", "src/external.ts", "src/local.ts"),
            parsed.files.keys.sorted(),
        )
        assertEquals(listOf("external"), parsed.files.getValue("src/external.ts").marks.map { it.id })
        assertEquals(listOf("local-added"), store.getMarks(root, "src/added-locally.ts").map { it.id })
        assertEquals(listOf("external"), store.getMarks(root, "src/external.ts").map { it.id })
    }

    @Test
    fun `external deletion of marks file clears the cache on reload`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.ensureRootLoaded(root)
        store.updateFileMarks(root, "src/a.ts") { listOf(createMark("m1")) }
        Files.delete(marksFilePath(root))

        val reloaded = store.reloadRoot(root)

        assertTrue(reloaded)
        assertTrue(store.getMarks(root, "src/a.ts").isEmpty())
        assertTrue(store.getTrackedFilePaths(root).isEmpty())
        assertFalse(store.reloadRoot(root))
    }

    @Test
    fun `cached entries remain readable after the root directory disappears and removeRoots cleans up`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.updateFileMarks(root, "src/a.ts") { listOf(createMark("m1")) }

        deleteRecursively(root)

        assertTrue(store.isRootLoaded(root))
        assertEquals(listOf("m1"), store.getMarks(root, "src/a.ts").map { it.id })
        assertEquals(listOf("src/a.ts"), store.getTrackedFilePaths(root))

        store.removeRoots(listOf(root))

        assertFalse(store.isRootLoaded(root))
        assertTrue(store.getMarks(root, "src/a.ts").isEmpty())

        Files.createDirectories(root)
        Files.createDirectories(marksFilePath(root).parent)
        Files.writeString(
            marksFilePath(root),
            serializeMarksFile(MarksFile(files = mapOf("src/b.ts" to FileMarks(listOf(createMark("m2")))))),
            StandardCharsets.UTF_8,
        )
        store.ensureRootLoaded(root)
        assertEquals(listOf("m2"), store.getMarks(root, "src/b.ts").map { it.id })
    }

    @Test
    fun `root loaded before its directory exists keeps one entry when the directory appears later`() {
        val root = tempDirectory.resolve("late-root")
        val store = createStore()
        store.ensureRootLoaded(root)
        assertTrue(store.isRootLoaded(root))
        assertTrue(store.getMarks(root, "src/a.ts").isEmpty())

        Files.createDirectories(root)
        Files.createDirectories(marksFilePath(root).parent)
        Files.writeString(
            marksFilePath(root),
            serializeMarksFile(MarksFile(files = mapOf("src/a.ts" to FileMarks(listOf(createMark("m1")))))),
            StandardCharsets.UTF_8,
        )
        store.ensureRootLoaded(root)
        assertTrue(store.reloadRoot(root))

        assertEquals(listOf("m1"), store.getMarks(root, "src/a.ts").map { it.id })
        store.removeRoots(listOf(root))
        assertFalse(store.isRootLoaded(root))
    }

    @Test
    fun `removeRoots disposes the entry and later loads recreate it`() {
        val root = createRootDirectory("root")
        val store = createStore()
        store.updateFileMarks(root, "src/a.ts") { listOf(createMark("m1")) }

        store.removeRoots(listOf(root))

        assertFalse(store.isRootLoaded(root))
        assertTrue(store.getMarks(root, "src/a.ts").isEmpty())

        store.ensureRootLoaded(root)
        assertEquals(listOf("m1"), store.getMarks(root, "src/a.ts").map { it.id })
    }

    private fun createStore(
        adapter: MarksStorageAdapter = LocalMarksStorageAdapter(),
        retryScheduler: MarksRetryScheduler = DefaultMarksRetryScheduler,
    ): WorkspaceMarksStore {
        val store = WorkspaceMarksStore(
            storageAdapter = adapter,
            logMessage = { message -> logMessages.add(message) },
            retryDelayMilliseconds = 10_000L,
            retryScheduler = retryScheduler,
        )
        createdStores.add(store)
        return store
    }

    private fun createRootDirectory(name: String): Path {
        return Files.createDirectories(tempDirectory.resolve(name))
    }

    private fun deleteRecursively(directory: Path) {
        if (!Files.exists(directory)) {
            return
        }
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun marksFilePath(rootDirectory: Path): Path {
        return rootDirectory.resolve(MARKS_DIRECTORY).resolve("marks.json")
    }

    private fun createMark(id: String, suffix: Int = 0): Mark {
        return Mark(
            id = id,
            startLine = 0,
            endLine = 0,
            state = MarkState.REVIEWED,
            textHash = hashMarkedLines(listOf("line-$suffix"), 0, 0),
            markedAt = "2026-10-24T10:00:00Z",
        )
    }

    private class FailingWriteAdapter : MarksStorageAdapter by LocalMarksStorageAdapter() {
        var failingWriteRoot: Path? = null

        override fun writeText(filePath: Path, content: String) {
            val failingRoot = failingWriteRoot
            if (failingRoot != null && filePath.startsWith(failingRoot)) {
                throw IOException("write failed under $failingRoot")
            }
            LocalMarksStorageAdapter().writeText(filePath, content)
        }
    }

    @Test
    fun `slow write on one root does not block other roots or cache reads on storeLock`() {
        val rootA = createRootDirectory("root-a")
        val rootB = createRootDirectory("root-b")
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val blockWrites = AtomicBoolean(false)
        val delegate = LocalMarksStorageAdapter()
        val adapter = object : MarksStorageAdapter by delegate {
            override fun writeText(filePath: Path, content: String) {
                if (filePath.toString().startsWith(rootA.toString()) && blockWrites.compareAndSet(true, false)) {
                    writeEntered.countDown()
                    releaseWrite.await(15, TimeUnit.SECONDS)
                }
                delegate.writeText(filePath, content)
            }
        }
        val store = createStore(adapter)
        store.updateFileMarks(rootA, "src/a.ts") { listOf(createMark("a1")) }
        store.updateFileMarks(rootB, "src/b.ts") { listOf(createMark("b1")) }

        val executor = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "store-lock-scope-test").apply { isDaemon = true }
        }
        try {
            blockWrites.set(true)
            val slowWrite = executor.submit<MarksTransactionStatus> {
                store.updateFileMarks(rootA, "src/a.ts") { listOf(createMark("a2")) }
            }
            assertTrue(writeEntered.await(5, TimeUnit.SECONDS))

            val cacheRead = executor.submit<List<String>> {
                store.getMarks(rootA, "src/a.ts").map { it.id }
            }
            assertEquals(listOf("a1"), cacheRead.get(1, TimeUnit.SECONDS))

            val otherRootWrite = executor.submit<MarksTransactionStatus> {
                store.updateFileMarks(rootB, "src/b.ts") { listOf(createMark("b2")) }
            }
            assertEquals(MarksTransactionStatus.WRITTEN, otherRootWrite.get(2, TimeUnit.SECONDS))

            val otherRootReload = executor.submit<Boolean> {
                store.reloadRoot(rootB)
            }
            assertFalse(otherRootReload.get(2, TimeUnit.SECONDS))

            releaseWrite.countDown()
            assertEquals(MarksTransactionStatus.WRITTEN, slowWrite.get(5, TimeUnit.SECONDS))
        } finally {
            releaseWrite.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `two independent stores writing the same root do not collide on temporary files`() {
        val root = createRootDirectory("shared-root")
        val firstRenameEntered = CountDownLatch(1)
        val releaseFirstRename = CountDownLatch(1)
        val blockFirstRename = AtomicBoolean(true)
        val delegate = LocalMarksStorageAdapter()
        val adapter = object : MarksStorageAdapter by delegate {
            override fun rename(sourcePath: Path, targetPath: Path) {
                if (blockFirstRename.compareAndSet(true, false)) {
                    firstRenameEntered.countDown()
                    releaseFirstRename.await(15, TimeUnit.SECONDS)
                }
                delegate.rename(sourcePath, targetPath)
            }
        }
        val storeOne = createStore(adapter)
        val storeTwo = createStore(adapter)
        storeOne.ensureRootLoaded(root)
        storeTwo.ensureRootLoaded(root)

        val executor = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "dual-store-temp-test").apply { isDaemon = true }
        }
        try {
            // Each store instance re-reads on its own; cross-process read-modify-write
            // merge locking is a separate contract topic (P2-6d). This verifies
            // unique temporary files, atomic replacement, and independent renames.
            val firstFuture = executor.submit<MarksTransactionStatus> {
                storeOne.updateFileMarks(root, "src/a.ts") { listOf(createMark("from-one")) }
            }
            assertTrue(firstRenameEntered.await(5, TimeUnit.SECONDS))

            val secondFuture = executor.submit<MarksTransactionStatus> {
                storeTwo.updateFileMarks(root, "src/b.ts") { listOf(createMark("from-two")) }
            }
            assertEquals(MarksTransactionStatus.WRITTEN, secondFuture.get(5, TimeUnit.SECONDS))

            releaseFirstRename.countDown()
            assertEquals(MarksTransactionStatus.WRITTEN, firstFuture.get(5, TimeUnit.SECONDS))

            val parsed = parseMarksFile(Files.readString(marksFilePath(root)))
            assertEquals(listOf("from-one"), parsed.files.getValue("src/a.ts").marks.map { it.id })
            val leftoverTempFiles = Files.list(marksDirectoryPath(root)).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".tmp") }.toList()
            }
            assertTrue(leftoverTempFiles.isEmpty())
        } finally {
            releaseFirstRename.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `background timer cache updates reach store callback with canonical root path`() {
        val root = createRootDirectory("retry-callback-root")
        val manualScheduler = ManualMarksRetryScheduler()
        try {
            val store = createStore(retryScheduler = manualScheduler)
            store.ensureRootLoaded(root)
            store.updateFileMarks(root, "src/a.ts") { listOf(createMark("before")) }
            val callbackRoots = Collections.synchronizedList(mutableListOf<Path>())
            store.onBackgroundCacheUpdated = { callbackRoot -> callbackRoots.add(callbackRoot) }

            Files.writeString(marksFilePath(root), "{ broken", StandardCharsets.UTF_8)
            assertFalse(store.reloadRoot(root))
            assertEquals(1, manualScheduler.pendingCount())

            val recoveredFile = MarksFile(
                files = mapOf("src/a.ts" to FileMarks(listOf(createMark("after-recovery")))),
            )
            Files.writeString(marksFilePath(root), serializeMarksFile(recoveredFile), StandardCharsets.UTF_8)
            assertTrue(manualScheduler.runNext())

            assertEquals(listOf(root), callbackRoots.toList())
            assertEquals(listOf("after-recovery"), store.getMarks(root, "src/a.ts").map { it.id })
            assertFalse(store.reloadRoot(root))
        } finally {
            manualScheduler.shutdown()
        }
    }

    private fun marksDirectoryPath(rootDirectory: Path): Path {
        return rootDirectory.resolve(MARKS_DIRECTORY)
    }
}
