# Color Marking Principles

> Terminology follows [terminology.md](./terminology.md). Synchronization and persistence principles are in [multi-ide-marks-sync.md](./multi-ide-marks-sync.md).

## 1. The bottom line for honest colors

- **Colors only trust the actual current text in the buffer**: for any line to show green (Reviewed) or amber-yellow (Question), the `textHash` of that line's buffer text must match the mark's recorded hash.
- Before every render, filter uniformly by recomputing `textHash` from the corresponding buffer lines; any mark that does not match is never drawn. It is preferable to briefly draw fewer marks at the moment the source file has been modified externally and the buffer has just switched than to ever paint color onto unrelated code.
- A mark fails as a **whole mark (that is, one marked block)**, without keeping partial lines: as soon as an edit touches any line inside a marked block, the whole mark becomes invalid and the entire block returns to the default uncolored state; there is no half-colored mark.

## 2. Effect of edits on marks

Apply the existing `applyTextChangesToMarks` rules in `core/changes.ts`:

- **Editing inside a marked block**: typing within any line of the marked block, modifying or deleting content, deleting a marked line, inserting or splitting lines in the middle of the block invalidates and removes that marked block; adjacent marked blocks are unaffected.
- **Whole-line insertion / deletion that does not touch the content of a marked block**:
  - Occurring above the marked block: the mark's `startLine` / `endLine` shift down / up accordingly; `id` and `textHash` stay unchanged;
  - Occurring below the marked block: the mark's position is unchanged;
  - Whole-line insertion at a boundary (for example, inserting a whole line at column 0 of the mark's first line, or pressing Enter at the end of the last line) follows the existing boundary rules, with hash validation ultimately deciding whether the mark is kept.
- **Fallback validation after shifting**: after the geometric transformation completes, every surviving mark must pass `textHash` validation against the current buffer line text; any mark that fails is dropped.

## 3. Display source in the two states

- **Clean state**: the buffer matches the source file; display the marks for that source file from the persisted `marks.json`, with one hash-filtering pass against the buffer lines before rendering as a fallback.
- **Dirty state**: the buffer differs from the source file; display this IDE's in-memory mark draft. The in-memory mark draft is updated by `applyTextChangesToMarks` on every text change (typing, paste, delete, Ctrl+Z, Redo), and is likewise hash-filtered against the current buffer lines before rendering.
- In the dirty state, newly created or cleared marks only change the in-memory mark draft and are reflected on screen immediately; marks in the in-memory mark draft behave exactly like marks already written to `marks.json` under subsequent edits (editing any line inside a marked block invalidates the whole block; whole-line insertion or deletion above or below a block shifts its line numbers). After the save commit, the source file returns to the clean state and the display switches to the updated `marks.json`.

## 4. Coordinates and hashes for mark and clear operations

- **Clean state**: compute `textHash` from the current buffer lines (which equal the source file lines at that moment); the result is written to `marks.json` through a read-modify-write transaction.
- **Dirty state**: compute `textHash` directly from the current buffer lines and write it into the in-memory mark draft; on save commit, validate again against the just-saved source file lines and drop marks that do not match.
- Marks are stored independently per marked block: adjacent marks of the same state are **not merged**; each marking keeps its own `id`, range, and `textHash`, so editing one block only invalidates that block while adjacent marked blocks keep their color.
- When overlaps occur, trim defensively according to the `normalizeMarks` rules: keep the mark with the earlier start line, trim the overlapping head of the later mark and recompute the hash for its trimmed range; drop marks that are completely covered. Recompute the hash only for marks whose range changed.

## 5. Invariant summary

1. Every colored line on screen must have buffer text whose hash matches the mark's recorded hash.
2. An edit touching any line of a marked block invalidates the whole mark (no color); whole-line insertion/deletion that does not touch content shifts the mark's line numbers to follow the code.
3. The clean state displays the persisted `marks.json`; the dirty state displays the in-memory mark draft; both pass through the per-render hash fallback check against buffer lines.
