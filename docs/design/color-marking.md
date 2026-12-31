# Color Marking Principles

> Terminology follows [terminology.md](./terminology.md). Synchronization and persistence principles are in [multi-ide-marks-sync.md](./multi-ide-marks-sync.md).

## 1. The bottom line for honest colors

- **Colors only trust the actual current text in the buffer**: for any line to show green (Reviewed) or amber-yellow (Question), the `textHash` of that line's buffer text must match the mark's recorded hash.
- Before every render, filter uniformly by recomputing `textHash` from the corresponding buffer lines; any mark that does not match is never drawn. It is preferable to briefly draw fewer marks at the moment the source file has been modified externally and the buffer has just switched than to ever paint color onto unrelated code.
- A mark fails as a **whole mark (that is, one marked block)**, without keeping partial lines: as soon as an edit touches any line inside a marked block, the whole mark becomes invalid and the entire block returns to the default uncolored state; there is no half-colored mark.

## 2. Effect of edits on marks

### Line text and hashing

- The line array of a buffer or source file is produced by stripping one leading U+FEFF (BOM) if present (a BOM elsewhere is preserved), converting every CRLF or lone CR to LF, and splitting on LF. Empty text yields one empty line; text ending in LF yields a trailing empty line.
- `textHash` is `sha256:` plus 64 lowercase hex digits over the marked lines joined by `\n` with no trailing newline, computed over those line texts as UTF-8.
- A document is in the clean state only when `isDirty` is false and the normalized buffer text equals the normalized source text using the same BOM/line-ending normalization; otherwise it is dirty.

### Edit transform rules (`applyTextChangesToMarks`)

- Changes are replacements in pre-change coordinates and a batch is applied from the end of the document towards the start, regardless of its order in the array. Marks are validated against the resulting line array after the geometric transform.
- For a pure insertion at `(line, character)` with non-empty text (the first applicable case wins):
  - `line < startLine`: the mark shifts down by the inserted newline count;
  - `line > endLine`: unchanged;
  - `line == startLine`, `character == 0`, and the inserted text ends with a newline: the mark shifts down by the inserted newline count (inserting whole lines before the first marked line);
  - `line == endLine` and the inserted text starts with a newline: unchanged (inserting after the last marked line; hash validation removes the mark if the insertion actually split that line);
  - any other insertion inside or at the boundary of a marked line: invalidated.
- For a replacement of a non-empty range (the first applicable case wins):
  - entirely above the mark (`endLine < startLine`): the mark shifts by the line delta `newlineCount - (changeEndLine - changeStartLine)`;
  - ending at column 0 of the mark's first line (`changeStartLine < markStartLine`, `changeEndLine == markStartLine`, `changeEndCharacter == 0`): shifts by the line delta only when the replacement text ends with a newline, or is empty and starts at column 0; otherwise invalidated (unmarked content was merged into the first marked line);
  - starting after the mark's last line (`changeStartLine > markEndLine`): unchanged;
  - starting on the mark's last line, extending beyond it, and starting with a newline: unchanged for now, with hash validation deciding whether the line break replacement kept the marked line intact;
  - any other replacement touching a marked line: invalidated.
- After applying all changes, drop marks whose recorded range is invalid or outside the resulting document and marks whose `textHash` does not match the resulting lines, then return surviving marks sorted by `startLine`. Surviving marks keep their `id`, range adjustment, `textHash`, and `markedAt`; adjacent marked blocks are unaffected by an edit that invalidates another block.

## 3. Display source in the two states

- **Clean state**: the buffer matches the source file; display the marks for that source file from the persisted `marks.json`, with one hash-filtering pass against the buffer lines before rendering as a fallback.
- **Dirty state**: the buffer differs from the source file; display this IDE's in-memory mark draft. The in-memory mark draft is updated by `applyTextChangesToMarks` on every text change (typing, paste, delete, Ctrl+Z, Redo), and is likewise hash-filtered against the current buffer lines before rendering.
- In the dirty state, newly created or cleared marks only change the in-memory mark draft and are reflected on screen immediately; marks in the in-memory mark draft behave exactly like marks already written to `marks.json` under subsequent edits (editing any line inside a marked block invalidates the whole block; whole-line insertion or deletion above or below a block shifts its line numbers). After the save commit, the source file returns to the clean state and the display switches to the updated `marks.json`.

## 4. Coordinates and hashes for mark and clear operations

- **Selection to line range:** normalize reversed start/end positions first; a selection whose start equals its end is empty and has no range; otherwise the result is the inclusive whole-line range from the start line to the end line, except that a selection ending at column 0 of a later line excludes that trailing line. If the range is empty after that adjustment, there is no range.
- **Clean state**: compute `textHash` from the current buffer lines (which equal the source file lines at that moment); the result is written to `marks.json` through a read-modify-write transaction.
- **Dirty state**: compute `textHash` directly from the current buffer lines and write it into the in-memory mark draft; on save commit, validate again against the just-saved source file lines and drop marks that do not match.
- **Mark and clear command evaluation:** validate the supplied marks against the current lines first, dropping marks with invalid ranges or failed `textHash`; validation preserves the input mark order and returns cloned marks. An empty line array yields no marks. Clamp the requested range to `[0, lines.length - 1]`; if the clamped range is empty, return the valid marks unchanged.
- **Mark commands (`applyMarkState`):** if the clamped range is fully covered by marks of the requested state without gaps, the command is a no-op that preserves existing ids, hashes, and `markedAt` and consumes no new ids. Otherwise every mark intersecting the clamped range is cropped around it: marks outside are unchanged; each surviving piece (the part left of the range, then the part right of the range) becomes a new mark with a fresh id, the same state and `markedAt`, and a recomputed `textHash`. A new mark covering the clamped range is appended with the next fresh id, the requested state, the recomputed hash, and `markedAt` equal to the current operation time. Fresh ids are allocated in this order: intersecting marks are processed in input mark order, each mark's left piece before its right piece, and the new block after all cropped pieces. Normalize the result with `normalizeMarks`.
- **Clear commands (`clearMarksInRange`):** apply the same validation, clamping, and cropping rules without appending a new block. If no mark intersects the clamped range, return the valid marks unchanged and consume no new ids.
- **`normalizeMarks` rules:** drop marks with `startLine < 0`, `endLine < startLine`, or `endLine >= lines.length`; sort by `startLine` then `endLine` (for equal `startLine`, the shorter mark sorts first); do not validate hashes and preserve `textHash` for every mark whose range is unchanged; never merge adjacent marks; for overlaps keep the earlier mark, trim the overlapping head of the later mark while keeping its `id` and `markedAt` and recomputing only that trimmed mark's `textHash`, or drop the later mark if it is fully covered; never generate ids.
- Marks are stored independently per marked block: adjacent marks of the same state are **not merged**; each marking keeps its own `id`, range, and `textHash`, so editing one block only invalidates that block while adjacent marked blocks keep their color.
- When overlaps occur, resolve them defensively according to the `normalizeMarks` rules above: keep the mark with the earlier start line, trim the overlapping head of the later mark and recompute the hash for its trimmed range; drop marks that are completely covered. Recompute the hash only for marks whose range changed.

## 5. Invariant summary

1. Every colored line on screen must have buffer text whose hash matches the mark's recorded hash.
2. An edit touching any line of a marked block invalidates the whole mark (no color); whole-line insertion/deletion that does not touch content shifts the mark's line numbers to follow the code.
3. The clean state displays the persisted `marks.json`; the dirty state displays the in-memory mark draft; both pass through the per-render hash fallback check against buffer lines.
