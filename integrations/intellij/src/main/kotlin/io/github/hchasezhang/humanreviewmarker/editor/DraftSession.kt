package io.github.hchasezhang.humanreviewmarker.editor

import io.github.hchasezhang.humanreviewmarker.core.DocumentState
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkDraft
import io.github.hchasezhang.humanreviewmarker.core.MarkOperationContext
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.TextChange
import io.github.hchasezhang.humanreviewmarker.core.applyDraftChanges
import io.github.hchasezhang.humanreviewmarker.core.clearAllInDraft
import io.github.hchasezhang.humanreviewmarker.core.clearRangeInDraft
import io.github.hchasezhang.humanreviewmarker.core.createMarkDraftWithChanges
import io.github.hchasezhang.humanreviewmarker.core.mapRelativePathUnderRename
import io.github.hchasezhang.humanreviewmarker.core.markRangeInDraft
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A rename or move between workspace roots expressed with POSIX relative paths. */
data class DraftPathRename(
    val oldRootDirectory: Path,
    val oldRelativePath: String,
    val newRootDirectory: Path,
    val newRelativePath: String,
)

/** A pending commit whose target was redirected by an in-process rename. */
data class PendingCommitMigration(
    val previousKey: String,
    val newEntry: PendingMarkCommit,
    val displacedKey: String?,
)

/** A save commit that failed to write `marks.json` and waits for a retry. */
class PendingMarkCommit(
    val key: String,
    val rootDirectory: Path,
    val relativePath: String,
    val draft: MarkDraft,
    val savedLines: List<String>,
    retryCount: Int = 0,
) {
    var retryCount: Int = retryCount
        private set
    var retryInFlight: Boolean = false
        private set

    internal fun markRetryInFlight() {
        retryInFlight = true
    }

    internal fun markRetryFinished() {
        retryInFlight = false
    }

    internal fun incrementRetryCount(): Int {
        retryCount += 1
        return retryCount
    }
}

/**
 * Owns the in-memory mark drafts, per-file document states, session epochs, and
 * pending save commits for one project. The controller drives draft and state
 * mutations on the EDT; maps and monotonic counters also allow thread-safe reads
 * from background transactions. Retry lifecycle flags change only through the
 * methods on this class.
 */
class DraftSession {
    private val drafts = ConcurrentHashMap<String, MarkDraft>()
    private val states = ConcurrentHashMap<String, DocumentState>()
    private val pendingCommits = ConcurrentHashMap<String, PendingMarkCommit>()
    private val revisions = ConcurrentHashMap<String, AtomicLong>()
    private val epochs = ConcurrentHashMap<String, Long>()
    private val saveRequests = ConcurrentHashMap<String, Long>()
    private val lifecycleSequence = AtomicLong(0L)

    fun draftFor(key: String): MarkDraft? = drafts[key]

    fun stateFor(key: String): DocumentState? = states[key]

    fun pendingCommitFor(key: String): PendingMarkCommit? = pendingCommits[key]

    fun pendingCommitsSnapshot(): List<PendingMarkCommit> = pendingCommits.values.toList()

    fun revisionFor(key: String): Long = revisions[key]?.get() ?: 0L

    /** Monotonic generation of the file session, invalidated on teardown and save handoff. */
    fun epochFor(key: String): Long = epochs[key] ?: 0L

    fun bumpEpoch(key: String): Long {
        val next = lifecycleSequence.incrementAndGet()
        epochs.merge(key, next, ::maxOf)
        return next
    }

    /** Monotonic counter of completed save requests observed for a file. */
    fun saveRequestFor(key: String): Long = saveRequests[key] ?: 0L

    fun bumpSaveRequest(key: String): Long {
        val next = lifecycleSequence.incrementAndGet()
        saveRequests.merge(key, next, ::maxOf)
        return next
    }

    fun setState(key: String, state: DocumentState) {
        states[key] = state
    }

    /**
     * Applies a document edit to the file's draft, creating the draft from the
     * persisted baseline (or the pending commit snapshot) when absent.
     */
    fun applyDocumentChange(
        key: String,
        changes: List<TextChange>,
        linesAfter: List<String>,
        baselineMarks: () -> List<Mark>,
    ): MarkDraft? {
        if (changes.isEmpty()) {
            return drafts[key]
        }
        val existing = drafts[key]
        val next = when {
            existing != null -> applyDraftChanges(existing, changes, linesAfter)
            pendingCommits[key] != null ->
                applyDraftChanges(pendingCommits.getValue(key).draft, changes, linesAfter)
            else -> createMarkDraftWithChanges(baselineMarks(), changes, linesAfter)
        }
        drafts[key] = next
        bumpRevision(key)
        return next
    }

    /**
     * Creates the draft for a document that is already dirty without recorded
     * change events (startup restore or an edit made before the root finished
     * loading). `changes` is the whole-line diff from `pendingBase.savedLines`
     * when [pendingBase] is non-null, otherwise from the persisted source lines,
     * to `bufferLines`. An existing draft is returned unchanged; [pendingBase]
     * is the single base chosen by the caller.
     */
    fun applyInitialDraft(
        key: String,
        changes: List<TextChange>,
        bufferLines: List<String>,
        pendingBase: PendingMarkCommit?,
        baselineMarks: () -> List<Mark>,
    ): MarkDraft {
        val existing = drafts[key]
        if (existing != null) {
            return existing
        }
        val baseDraft = pendingBase?.draft
        val next = if (baseDraft != null) {
            applyDraftChanges(baseDraft, changes, bufferLines)
        } else {
            createMarkDraftWithChanges(baselineMarks(), changes, bufferLines)
        }
        drafts[key] = next
        bumpRevision(key)
        return next
    }

    fun applyMarkCommand(
        key: String,
        lines: List<String>,
        startLine: Int,
        endLine: Int,
        state: MarkState,
        context: MarkOperationContext,
    ): MarkDraft? {
        val draft = drafts[key] ?: return null
        val next = markRangeInDraft(draft, lines, startLine, endLine, state, context)
        return replaceDraft(key, draft, next)
    }

    fun applyClearCommand(
        key: String,
        lines: List<String>,
        startLine: Int,
        endLine: Int,
        newId: () -> String,
    ): MarkDraft? {
        val draft = drafts[key] ?: return null
        val next = clearRangeInDraft(draft, lines, startLine, endLine, newId)
        return replaceDraft(key, draft, next)
    }

    fun applyClearAllCommand(key: String): MarkDraft? {
        val draft = drafts[key] ?: return null
        val next = clearAllInDraft(draft)
        return replaceDraft(key, draft, next)
    }

    /** Discards the draft and bumps the revision when one existed. */
    fun discardDraft(key: String): Boolean {
        if (drafts.remove(key) == null) {
            return false
        }
        bumpRevision(key)
        return true
    }

    /**
     * Discards the draft and document state when its last editor closes while
     * keeping pending disk retries. Revision and epoch counters advance and are
     * never reset so stale async callbacks cannot collide with a new session.
     */
    fun clearDocument(key: String) {
        drafts.remove(key)
        states.remove(key)
        bumpRevision(key)
        bumpEpoch(key)
    }

    fun trackedKeys(): Set<String> {
        return drafts.keys + states.keys + pendingCommits.keys
    }

    /**
     * Redirects drafts, document states, revision counters, and pending commits
     * whose absolute paths equal or live under the renamed path. Returns the
     * pending commit entries that were replaced so callers can reschedule
     * their retries against the new target.
     */
    fun migrateRenamedPaths(rename: DraftPathRename): List<PendingCommitMigration> {
        val oldBase = rename.oldRootDirectory.resolve(rename.oldRelativePath).toAbsolutePath().normalize()
        val newBase = rename.newRootDirectory.resolve(rename.newRelativePath).toAbsolutePath().normalize()
        if (toPosixPathString(oldBase) == toPosixPathString(newBase)) {
            return emptyList()
        }
        migrateKeyedEntries(drafts, oldBase, newBase)
        migrateKeyedEntries(states, oldBase, newBase)
        migrateKeyedEntries(revisions, oldBase, newBase)
        migrateKeyedEntries(epochs, oldBase, newBase)
        migrateKeyedEntries(saveRequests, oldBase, newBase)
        val migrations = mutableListOf<PendingCommitMigration>()
        for (entry in pendingCommits.values.toList()) {
            val mappedKey = mapAbsoluteKeyUnderRename(entry.key, oldBase, newBase) ?: continue
            if (mappedKey == entry.key) {
                continue
            }
            val mappedRelativePath = mapRelativePathUnderRename(
                entry.relativePath,
                rename.oldRelativePath,
                rename.newRelativePath,
            ) ?: continue
            if (!pendingCommits.remove(entry.key, entry)) {
                continue
            }
            val displacedEntry = pendingCommits[mappedKey]
            val newEntry = PendingMarkCommit(
                key = mappedKey,
                rootDirectory = rename.newRootDirectory,
                relativePath = mappedRelativePath,
                draft = entry.draft,
                savedLines = entry.savedLines,
                retryCount = entry.retryCount,
            )
            pendingCommits[mappedKey] = newEntry
            migrations.add(
                PendingCommitMigration(
                    previousKey = entry.key,
                    newEntry = newEntry,
                    displacedKey = displacedEntry?.key,
                ),
            )
        }
        return migrations
    }

    fun enqueuePendingCommit(
        key: String,
        rootDirectory: Path,
        relativePath: String,
        draft: MarkDraft,
        savedLines: List<String>,
    ): PendingMarkCommit {
        val entry = PendingMarkCommit(key, rootDirectory, relativePath, draft, savedLines)
        pendingCommits[key] = entry
        return entry
    }

    fun removePendingCommit(key: String) {
        pendingCommits.remove(key)
    }

    fun removePendingCommitIfSame(key: String, expected: PendingMarkCommit): Boolean {
        expected.markRetryFinished()
        return pendingCommits.remove(key, expected)
    }

    fun beginPendingRetry(key: String, expected: PendingMarkCommit): Boolean {
        synchronized(pendingCommits) {
            if (pendingCommits[key] !== expected || expected.retryInFlight) {
                return false
            }
            expected.markRetryInFlight()
            return true
        }
    }

    fun finishPendingRetryFailure(key: String, expected: PendingMarkCommit): Int? {
        synchronized(pendingCommits) {
            expected.markRetryFinished()
            if (pendingCommits[key] !== expected) {
                return null
            }
            return expected.incrementRetryCount()
        }
    }

    fun finishPendingRetrySuccess(key: String, expected: PendingMarkCommit): Boolean {
        synchronized(pendingCommits) {
            expected.markRetryFinished()
            return pendingCommits.remove(key, expected)
        }
    }

    fun releasePendingRetry(entry: PendingMarkCommit) {
        synchronized(pendingCommits) {
            entry.markRetryFinished()
        }
    }

    fun clear() {
        synchronized(pendingCommits) {
            drafts.clear()
            states.clear()
            pendingCommits.clear()
            revisions.clear()
            epochs.clear()
            saveRequests.clear()
            lifecycleSequence.incrementAndGet()
        }
    }

    private fun replaceDraft(key: String, previous: MarkDraft, next: MarkDraft): MarkDraft {
        if (next != previous) {
            drafts[key] = next
            bumpRevision(key)
        }
        return next
    }

    private fun bumpRevision(key: String) {
        val next = lifecycleSequence.incrementAndGet()
        val counter = revisions.getOrPut(key) { AtomicLong(0) }
        counter.accumulateAndGet(next, ::maxOf)
    }

    private fun <T> migrateKeyedEntries(
        entries: ConcurrentHashMap<String, T>,
        oldBase: Path,
        newBase: Path,
    ) {
        for (key in entries.keys.toList()) {
            val mappedKey = mapAbsoluteKeyUnderRename(key, oldBase, newBase) ?: continue
            if (mappedKey == key) {
                continue
            }
            val value = entries.remove(key) ?: continue
            entries[mappedKey] = value
        }
    }

}

/**
 * Maps an absolute document key equal to or nested under [oldBase] to [newBase]
 * using case-sensitive POSIX string prefixes and directory boundaries, even on
 * hosts whose `Path.equals` is case-insensitive. Only an identical mapped key
 * string is considered unchanged.
 */
internal fun mapAbsoluteKeyUnderRename(key: String, oldBase: Path, newBase: Path): String? {
    val keyPosix = try {
        toPosixPathString(Path.of(key).toAbsolutePath().normalize())
    } catch (_: Exception) {
        return null
    }
    val oldBasePosix = toPosixPathString(oldBase.toAbsolutePath().normalize())
    val normalizedNewBase = newBase.toAbsolutePath().normalize()
    val newBasePosix = toPosixPathString(normalizedNewBase)
    val mappedPosix = mapRelativePathUnderRename(keyPosix, oldBasePosix, newBasePosix) ?: return null
    val suffix = mappedPosix.removePrefix(newBasePosix).removePrefix("/")
    return if (suffix.isEmpty()) {
        normalizedNewBase.toString()
    } else {
        normalizedNewBase.resolve(suffix).normalize().toString()
    }
}

private fun toPosixPathString(path: Path): String {
    return path.toString().replace('\\', '/')
}
