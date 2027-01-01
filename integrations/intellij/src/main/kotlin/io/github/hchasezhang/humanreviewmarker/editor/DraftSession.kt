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
    var retryCount: Int = 0,
) {
    var retryInFlight: Boolean = false
}

/**
 * Owns the in-memory mark drafts, per-file document states, and pending save
 * commits for one project. State mutations run on the UI thread; background
 * tasks only read the thread-safe revision counters and immutable snapshots
 * they were handed.
 */
class DraftSession {
    private val drafts = ConcurrentHashMap<String, MarkDraft>()
    private val states = ConcurrentHashMap<String, DocumentState>()
    private val pendingCommits = ConcurrentHashMap<String, PendingMarkCommit>()
    private val revisions = ConcurrentHashMap<String, AtomicLong>()

    fun draftFor(key: String): MarkDraft? = drafts[key]

    fun stateFor(key: String): DocumentState? = states[key]

    fun pendingCommitFor(key: String): PendingMarkCommit? = pendingCommits[key]

    fun pendingCommitsSnapshot(): List<PendingMarkCommit> = pendingCommits.values.toList()

    fun revisionFor(key: String): Long = revisions[key]?.get() ?: 0L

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
     * loading). `changes` is the whole-line diff from the persisted source
     * lines (or `pendingAtSnapshot.savedLines`) to the buffer lines. An
     * existing draft is returned unchanged.
     */
    fun applyInitialDraft(
        key: String,
        changes: List<TextChange>,
        bufferLines: List<String>,
        pendingAtSnapshot: PendingMarkCommit?,
        baselineMarks: () -> List<Mark>,
    ): MarkDraft {
        val existing = drafts[key]
        if (existing != null) {
            return existing
        }
        val baseDraft = (pendingCommits[key] ?: pendingAtSnapshot)?.draft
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

    /** Discards the draft and forgets the document state when its last editor closes. */
    fun clearDocument(key: String) {
        if (drafts.remove(key) != null) {
            bumpRevision(key)
        }
        states.remove(key)
        revisions.remove(key)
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
        if (oldBase == newBase) {
            return emptyList()
        }
        migrateKeyedEntries(drafts, oldBase, newBase)
        migrateKeyedEntries(states, oldBase, newBase)
        migrateKeyedEntries(revisions, oldBase, newBase)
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
        if (pendingCommits[key] !== expected) {
            return false
        }
        pendingCommits.remove(key)
        return true
    }

    fun clear() {
        drafts.clear()
        states.clear()
        pendingCommits.clear()
        revisions.clear()
    }

    private fun replaceDraft(key: String, previous: MarkDraft, next: MarkDraft): MarkDraft {
        if (next != previous) {
            drafts[key] = next
            bumpRevision(key)
        }
        return next
    }

    private fun bumpRevision(key: String) {
        revisions.getOrPut(key) { AtomicLong(0) }.incrementAndGet()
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

/** Maps an absolute document key equal to or nested under [oldBase] to [newBase]. */
internal fun mapAbsoluteKeyUnderRename(key: String, oldBase: Path, newBase: Path): String? {
    val keyPath = try {
        Path.of(key).toAbsolutePath().normalize()
    } catch (_: Exception) {
        return null
    }
    if (keyPath == oldBase) {
        return newBase.toString()
    }
    if (!keyPath.startsWith(oldBase)) {
        return null
    }
    return newBase.resolve(oldBase.relativize(keyPath)).normalize().toString()
}
