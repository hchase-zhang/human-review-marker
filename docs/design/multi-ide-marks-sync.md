# Principles for Persisted `marks.json` and In-Memory Mark Draft Interaction Across IDEs

> Status: confirmed principles (follow these before implementation)
> Scope: all Human Review Marker plugin implementations supporting different IDEs (VS Code family first; IntelliJ Platform IDEs will follow the same contract later).
> Terminology follows [terminology.md](./terminology.md).

## 1. Core model

- **The source file is the single source of truth**: the persisted `marks.json` only records marks that correspond to the current source file content; any edits to the buffer in the dirty state must not modify `marks.json`.
- **Each source file has only two states**:
  - **Clean state**: the buffer matches the source file and has no unsaved modifications (`!document.isDirty`, and the contents match after stripping one leading BOM and normalizing CRLF/CR to LF, as defined in `color-marking.md` §2). The screen displays marks from `marks.json`.
  - **Dirty state**: the buffer differs from the source file and has unsaved modifications. `marks.json` remains unchanged; an in-memory mark draft is maintained only in the current IDE process memory, and the screen displays according to that in-memory mark draft.
- **In-memory mark draft lifecycle**:
  - Creation: when a source file transitions from the clean state to the dirty state, take the marks for that source file from the latest `marks.json` at that moment as the baseline, apply the current text change to generate the in-memory mark draft, and record the set of mark ids at the baseline (`baseIds`). When the document is already dirty but this process has no in-memory mark draft yet (for example IDE hot-exit restore before plugin activation, plugin-host restart restoring a dirty document, or unsaved edits made before listeners were registered), take the marks for that file from the latest persisted `marks.json` as the baseline (`baseIds` are those ids, `localIds` is empty), compute the line-level difference between the persisted source file lines and the current buffer lines, and pass those text changes to `applyTextChangesToMarks`; never use unshifted coordinates directly. If that document also has an unsettled pending commit retry, continue from that pending draft instead.
  - Update: every text change in the dirty state (typing, paste, delete, Ctrl+Z, Redo, etc.) updates the in-memory mark draft with `applyTextChangesToMarks`, and records the set of locally created mark ids during this dirty period (`localIds`).
  - Draft commands: mark and clear commands run in the dirty state update the draft's marks with the command semantics in `color-marking.md` §4, including its fresh-id allocation order. Any mark id present after a command but absent from the draft's marks before it is added to `localIds`; `baseIds` is never changed by draft commands, and existing `localIds` entries stay recorded even when their marks are later removed. Clearing all marks empties the draft marks while keeping `baseIds` and `localIds`.
  - Destruction: when any of the following occurs, immediately discard the in-memory mark draft and switch the screen back to the latest `marks.json`: ① the buffer returns to be fully consistent with the current source file without saving (undo/redo, Revert/Discard, external reload); ② the save commit completes; ③ the source file tab is closed (except an IDE rename, see §2.7). During the brief save handoff window between the normal save dirty-flag flip (`setDirty(false)`) and the `onDidSaveTextDocument` commit settling, the screen already displays according to `marks.json` while the draft is retained only as the commit input; if input resumes during that window, the same draft continues to be updated and this commit is skipped until the next save.
  - Closing without saving, Revert, choosing "Discard" in a conflict dialog, or an IDE crash loses the in-memory mark draft directly; the source file and `marks.json` are not affected in any way. Renaming a file or directory inside the IDE is not a close-and-discard: the old document's close event from that rename must not destroy its draft, which migrates to the new URI together with `baseIds`, `localIds`, and shifted line numbers.

### 1.1 Whole-line difference for dirty-document alignment

When a dirty document has no in-memory mark draft yet, the line-level difference between the persisted source file lines and the current buffer lines is computed as whole-line text changes in pre-change coordinates:

- Trim the common prefix of both line arrays, then the common suffix of the remaining portions.
- Diff the remaining middle by LCS; when the two candidates of the backtrace tie, choose deletion before insertion.
- Group each contiguous delete/insert run into one replacement hunk with `startLine` at the hunk start, `startCharacter` and `endCharacter` 0, `endLine` equal to `startLine` plus the number of removed lines, and `text` equal to the inserted lines joined by `\n` plus a trailing `\n` when non-empty, otherwise `""`.
- When `beforeMiddle.length * afterMiddle.length` exceeds `1,000,000`, emit the middle as one replacement hunk (all before lines removed, all after lines inserted) to keep the diff bounded.

## 2. Rules for each operation

### 2.1 Editing and undo (Ctrl+Z / Redo)

- Do not intercept or override the IDE's native undo/redo commands; `Ctrl+Z` / `Ctrl+Y` are ordinary text changes and go through the same in-memory mark draft update logic with no special branch.
- The in-memory mark draft is always updated based on the latest `marks.json`, therefore: **modify → save commit (the mark is removed from `marks.json`) → Ctrl+Z undoes the text so the buffer becomes dirty relative to the source file again**, the removed mark does not come back.
- Only when the buffer returns to be fully consistent with the current source file does the file enter the clean state and switch to displaying `marks.json`.
  - Example: the buffer content changes a marked-as-reviewed `abc` to `abd` and saves the commit; Ctrl+Z then changes the buffer back to `abc` — it is still dirty relative to the source file, so the display remains based on the in-memory mark draft and the mark does not return; saving again writes `abc` to disk, and the old mark still does not come back.

### 2.2 Mark and clear commands in the dirty state

- `Mark as Reviewed`, `Mark as Question`, `Clear Marks in Selection`, and `Clear All Marks in File` are allowed in the dirty state, and **only modify this IDE's in-memory mark draft, without changing `marks.json`**.
- Marks newly created in the dirty state are recorded in `localIds`; they can be written to `marks.json` only on save commit, and are discarded with the in-memory mark draft if not saved.

### 2.3 Save commit (read-modify-write merge)

Commit only on `onDidSaveTextDocument` when, after saving, `document.isDirty === false` (the source file has returned to the clean state) and the document has an in-memory mark draft; if input continues during saving (`isDirty` is still true, still in the dirty state), skip this commit, keep the in-memory mark draft, and wait for the next save. When there is no in-memory mark draft, do not rewrite `marks.json`.

**Persisted id convention**: an uncropped original mark keeps its id; any surviving piece produced by a partial clear or partial state change gets a fresh id. Fresh ids are allocated in the order defined in `color-marking.md` §4: intersecting marks are processed in input mark order, each mark's left piece before its right piece, and the new block after all cropped pieces. After another IDE partially crops a mark, the original id no longer exists in the latest `marks.json`, so this side's stale draft block does not survive via rule 1; the surviving pieces are treated as other-IDE additions under rule 2 (their line numbers are kept and validated against the saved source lines, and dropped by honest-color rules if local insertions washed out their text). This makes both "other-IDE clears/state changes are not overwritten by the old draft" and "local shifts for blocks untouched by other IDEs still apply via rule 1" hold at the same time.

Before writing `marks.json`, re-read the latest content of `marks.json` inside the write transaction, use the just-saved source file lines (the code lines after the source file was written to disk) for `textHash` validation, and finally keep the union of the following, normalized, sorted, and deduplicated:

1. **Marks still alive in this IDE's in-memory mark draft**: the `id` is still in the latest `marks.json`, or the `id` belongs to this IDE's `localIds`; the line numbers are the shifted line numbers from the in-memory mark draft, kept only if hash validation passes.
2. **Marks newly added by other IDEs**: entries in the latest `marks.json` whose `id` is in neither `baseIds` nor `localIds`; keep their line numbers, and keep them only if hash validation against the just-saved source file lines passes.

Concretely, the rule 1 draft marks are validated in draft order, the rule 2 latest-file marks are validated in latest-file order, and the two validated lists are concatenated and passed to `normalizeMarks`. Validation keeps a mark only when its range is within the saved lines and its `textHash` matches the recomputed hash. No ids are generated during the merge.

`normalizeMarks` remains a deterministic pure function defined in `color-marking.md` §4: it sorts by `startLine` then `endLine` (for equal `startLine`, the shorter mark first), drops invalid ranges, preserves `textHash` for unchanged ranges, resolves overlaps, and recomputes hashes only for trimmed ranges; it never generates or reassigns ids (a trimmed surviving mark keeps its id, while a fully covered later mark is dropped). Inputs from `applyMarkState` / `clearMarksInRange` are already non-overlapping after `cropMarksAroundRange`, so the overlap branch is not triggered by normal commands; `normalizeMarks` only performs defensive trimming when `mergeMarksOnSave` combines local draft marks with other-IDE additions across sources (the earlier-starting mark wins; on equal start lines the shorter mark wins, and the later mark's overlapping head is trimmed while keeping its id and recomputing its hash). Residual boundary: with three or more IDEs repeatedly overlapping across saves, a mark trimmed by `normalizeMarks` that keeps its id could theoretically be overwritten again by a third side's draft still holding the old range for that id; that very low-probability multi-side overlap scenario is outside this fix's scope, but in every case the buffer/source `textHash` validation still prevents coloring lines whose text does not match.

Effects:
- Marks deleted by other IDEs do not come back;
- Shifts caused by locally inserting or deleting lines above take effect;
- Marks newly created locally in the dirty state are written on save;
- Marks newly added by other IDEs are not lost while their text still matches;
- Any mark whose text has been washed out by changes is always dropped (honest colors take priority).

After the commit completes, destroy the in-memory mark draft and switch the screen back to the updated `marks.json`.

When the source file has been saved to the clean state but the `marks.json` write transaction fails, the draft moves to a pending-retry queue with automatic backoff retries (accelerated when the window regains focus or `marks.json` is successfully re-read after an external recovery), while the screen immediately renders the clean state from the persisted `marks.json`. While that pending entry exists, in-place stale-mark pruning for this file is frozen on this side (both clean validation and external-source watcher/focus stale-mark pruning), so old-position baseline marks are not deleted as stale before their shifted commit is retried; once a retry writes the merged result the freeze is lifted, and if the source file is deleted while pending the retry is dropped.

### 2.4 Multi-IDE sync (watching `marks.json`)

- Each IDE watches the persisted `marks.json` for create/modify/delete, supplemented by re-reading when the window regains focus as a fallback.
- Immediately re-read and update the underlying `store` cache after an external `marks.json` change, but **distinguish the source file state** (consistent with source file update logic):
  - **Clean state**: re-display according to the latest `marks.json`; when the source file is changed by another IDE saving, the IDE itself is responsible for reloading the new content into the buffer, and the per-render buffer line hash check prevents mis-painting at the moment of reload.
  - **Dirty state**: keep this IDE's in-memory mark draft unchanged, and do not change the screen because of external `marks.json` changes; marks deleted externally remain temporarily in the in-memory mark draft, marks newly added externally are not shown for now, and they settle on save commit or when returning to the clean state.
- Writes use a serialized queue + re-reading the latest `marks.json` for each transaction + atomic replacement (write a temporary file in the same directory, then rename over the target), avoiding half-written JSON or overwriting marks for other files with an old snapshot. The canonical serialization compared by watchers and persistence is defined in `spec/README.md`.
- Watcher events triggered by this IDE's own writes are deduplicated by comparing serialized content, so no write loop forms; when externally read JSON is corrupt, log and retry later, without popping up dialogs, clearing memory, or writing back an empty file.

### 2.5 Two IDEs modifying the same source file at the same time

- Each side maintains its own in-memory mark draft and neither changes `marks.json`.
- After one side saves first, the source file and `marks.json` are updated; the other side's in-memory mark draft remains unchanged.
- When the later-saving side saves, the IDE itself shows its native conflict dialog; the plugin does not intercept it:
  - **Overwrite**: triggers the save event and commits this side's in-memory mark draft per 2.3;
  - **Discard**: the IDE resets the buffer to the source file content, the source file enters the clean state, the in-memory mark draft is destroyed, and display switches to the latest `marks.json` (if a save event is still received afterward, there is no in-memory mark draft so `marks.json` is not rewritten);
  - Implementation contract for conflict discard: a failed conflicting save does not emit `onDidSaveTextDocument`; the save-attempt marker is cleared immediately by the subsequent Revert/content-reset event or Undo/Redo event (with a timeout fallback reconcile), and must not remain after Discard returns to the clean state to block draft destruction. Drafts retained for `onDidSaveTextDocument` exist only within an active save handoff/commit window;
  - **Cancel / Compare**: do not write to disk; both sides' state remains unchanged.

### 2.6 External programs directly modifying source files (git, scripts, editors without the plugin)

- Source file modifications made without saving through this plugin do not automatically update `marks.json`; the plugin watches workspace file changes and checks again as a fallback when the window regains focus.
- Only for source files that are in the **clean state** on this side and have mark records in `marks.json`, run in-place `textHash` validation against the current source file lines and remove invalid marks from `marks.json` through a read-modify-write transaction; do not guess line shifts across edits.
- Path classification and pruning decisions use workspace-folder-relative POSIX paths with case-sensitive, directory-boundary-aware prefix checks: a path is at or under a directory only when it equals it or starts with `directory/` (sibling names that merely share a string prefix do not match). After an external change, entries whose path is `.human-review-marker` or under `.human-review-marker/` are storage files and are never pruned as source files; files without marks are skipped; an open document is eligible for pruning only in the clean state, while unopened files with marks are eligible for in-place validation.
- **Frozen in the dirty state**: do not clean until save commit or until the file returns to the clean state, then settle uniformly.
- During the gap after an external source file modification when the IDE has not yet reloaded the buffer, treat it as "buffer differs from source file" and do not write incorrect coordinates into `marks.json`.

### 2.7 Rename and delete

- `onDidRenameFiles`: inside a write transaction, read the latest `marks.json` and migrate entries under the old path (including directory prefix) to the new path. Renaming or moving a file or directory inside the IDE also migrates in-memory mark drafts of affected dirty files in this process to the new path/URI, in addition to persisted `marks.json` entries; directory renames map nested entries by directory prefix boundaries. Path mapping uses the same case-sensitive, directory-boundary-aware rules as §2.6: an exact old path or a path nested under `oldPath/` maps to the new path with the nested suffix preserved, and sibling paths sharing a string prefix do not match.
- `onDidDeleteFiles`: inside a write transaction, remove the entries for the corresponding paths.
- External program deletion or rename: watch workspace file delete events, and at startup/window focus validate as a fallback whether the source file corresponding to each entry in `marks.json` still exists; remove entries for paths (including directory prefix) that no longer exist through a read-modify-write transaction. An external rename appears at the file system level as the old path disappearing; clean up old-path entries on that basis, do not guess old-to-new path correspondence, and do not migrate them to the new path.

## 3. Invariant summary

1. The persisted `marks.json` only carries marks consistent with the current source file; it does not carry coordinates or hashes from unsaved buffer content.
2. Unsaved modifications flow only within each IDE's in-memory mark draft; they are not written to disk and do not affect one another.
3. When `marks.json` changes: the clean state follows the update, while the dirty state keeps its own in-memory mark draft.
4. The save commit is the only exit for the in-memory mark draft to enter `marks.json`, and it must be merged via read-modify-write and validated before writing.
5. The clean state never renders an in-memory mark draft: the display source is chosen by document state, not by whether a draft reference is temporarily retained during a save handoff.
6. An abandoned or unsaved draft must never be written by a later unrelated save; only the draft belonging to the current dirty session may enter `marks.json` via a save commit.
