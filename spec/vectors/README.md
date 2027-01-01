# Behavior vectors

This directory holds cross-language behavior test vectors for the shared mark
logic. [`../marks.schema.json`](../marks.schema.json) defines the static shape
of `.human-review-marker/marks.json`; the vectors here define how that data
must change under hashing, document normalization, edits, mark commands,
dirty drafts, save merging, and marks-file parsing/serialization.

Every implementation (currently TypeScript in `integrations/vscode/`, later
Kotlin in `integrations/intellij/` and Rust in `shared/rust/`) must produce the
same expected results for these cases.

## Normative sources

The normative definitions for these vectors are
[`docs/design/color-marking.md`](../../docs/design/color-marking.md),
[`docs/design/multi-ide-marks-sync.md`](../../docs/design/multi-ide-marks-sync.md),
[`spec/marks.schema.json`](../marks.schema.json), and
[`spec/README.md`](../README.md). The operation descriptions below apply those
definitions to concrete inputs; if this README or any vector expectation
disagrees with them, the normative documents and schema govern. The reference
implementation in `integrations/vscode/src/core/` is used only to verify
conformance and to help generate candidate expected values after the expected
behavior has been confirmed against the normative sources; it is not itself
the specification.

## Scope

In scope: the host-independent pure logic in `src/core/`: `hash.ts`,
`document-state.ts`, `changes.ts`, `marks.ts`, `draft.ts`, `save-merge.ts`,
`schema.ts`, `selection.ts`, and `source-cleanup.ts`. Constants from `types.ts`
are exercised through the operations that depend on them.

Out of scope:

- `src/core/marks-persistence.ts` performs host file I/O, serialized
  read-modify-write transactions, and atomic file replacement through a host
  adapter; persistence timing, retry, and filesystem mechanics are covered by
  per-integration tests.
- Host integration modules (`store.ts`, `controller.ts`, `paths.ts`,
  `extension.ts`) cover editor events, decorations, commands, watchers, path
  conversion, and host persistence adapters; their behavior is verified by
  each integration's own tests, not by these vectors.

## Files

| File | Operations |
|---|---|
| `hash.json` | `hash-marked-lines` |
| `document-state.json` | `normalize-text-for-comparison`, `split-source-text-lines`, `resolve-document-state`, `compute-line-changes` |
| `changes.json` | `apply-text-changes-to-marks` |
| `marks.json` | `validate-marks-against-lines`, `normalize-marks`, `apply-mark-state`, `clear-marks-in-range` |
| `draft.json` | `create-mark-draft`, `apply-draft-changes`, `mark-range-in-draft`, `clear-range-in-draft`, `clear-all-in-draft` |
| `save-merge.json` | `merge-marks-on-save` |
| `schema.json` | `parse-marks-file`, `serialize-marks-file` |
| `selection.json` | `selection-to-line-range` |
| `source-cleanup.json` | `is-marks-storage-path`, `is-path-at-or-under`, `map-relative-path-under-rename`, `should-prune-stale-marks` |

Each file is UTF-8 JSON:

```json
{
  "version": 1,
  "description": "Area covered by this file.",
  "cases": [
    {
      "name": "Human-readable case name",
      "operation": "operation-identifier",
      "input": {},
      "expected": {}
    }
  ]
}
```

- `version` is the vector format version and is currently `1`.
- `operation` is one of the identifiers in the table above.
- Case names are unique within a file; a runner should report the file name,
  operation, and case name when a case fails.

## Shared data conventions

- **Lines** are line texts without trailing newlines. Line numbers are 0-based
  and inclusive, matching `marks.schema.json`.
- **Mark** objects use exactly the `marks.json` shape:
  `{ id, startLine, endLine, state, textHash, markedAt }`. `textHash` is
  `sha256:` plus 64 lowercase hex digits over the marked lines joined with
  `\n` and no trailing newline. `state` is `reviewed` or `question`.
- **TextChange** objects use pre-change document coordinates:
  `{ startLine, startCharacter, endLine, endCharacter, text }`. Changes in a
  batch are all interpreted against the document before the batch, not
  sequentially; they are applied from the end of the document towards the
  start, regardless of their order in the array.
- **Draft** objects use
  `{ marks, baseIds, localIds }`. `marks` is an ordered mark array.
  `baseIds` and `localIds` are sets of mark ids; in vector JSON they are
  canonicalized as lexicographically sorted unique arrays, and runners compare
  them as sets. Output mark arrays are always compared in order.
- **`newIds`** is a list of strings supplied to operations that create marks.
  The implementation must consume them in call order through a `newId()`
  generator; the runner fails if a vector supplies no id, or if the
  implementation consumes a different number of ids than supplied. Creation
  order is part of the contract: intersecting marks are processed in input
  `marks` array order, and each split mark allocates its left piece before its
  right piece; a newly created block gets its id after cropped pieces.
- **`now`** is the fixed RFC 3339 timestamp stored in `markedAt` for marks
  created or changed by that operation. Existing marks keep their `markedAt`.
- Expected mark arrays are compared as ordered arrays with every field equal.
- For `parse-marks-file`, the expected result is `{ "ok": true, "file": ... }`
  or `{ "ok": false }`. Only whether parsing succeeds or fails is part of the
  contract; error messages are implementation-defined.
- For `serialize-marks-file`, `expected.content` is the exact serialized text:
  two-space indentation, sorted file keys, omitted empty file entries, sorted
  marks with canonical field order, and a trailing newline, as specified in
  `spec/README.md`.
- For `selection-to-line-range`, `expected.range` is
  `{ startLine, endLine }` or `null` when the selection has no line range.
  For the `source-cleanup.json` operations, `expected.result` carries the
  boolean result or the mapped path string, and `null` when a path has no
  rename mapping.

## Operations

Semantics follow [`docs/design/color-marking.md`](../../docs/design/color-marking.md),
[`docs/design/multi-ide-marks-sync.md`](../../docs/design/multi-ide-marks-sync.md),
and [`spec/README.md`](../README.md). The points below summarize the rules the
vectors evaluate; the normative sources govern if they differ.

### Hashing and document state

- `hash-marked-lines`: input `{ lines, startLine, endLine }`; returns
  `{ textHash }` computed over `lines[startLine..endLine]` joined with `\n`,
  encoded as WHATWG UTF-8 (each unpaired surrogate encodes as `U+FFFD`).
- `normalize-text-for-comparison`: input `{ text }`; returns `{ text }` with
  one leading U+FEFF removed and every `\r\n` or lone `\r` replaced by `\n`.
  A BOM anywhere else is preserved.
- `split-source-text-lines`: input `{ sourceText }`; normalizes as above and
  splits on `\n`. An empty file yields `[""]`; a trailing newline yields a
  trailing empty line.
- `resolve-document-state`: input `{ isDirty, bufferText, sourceText }`;
  returns `{ state }`. Dirty whenever `isDirty` is true; otherwise clean only
  when normalized buffer and source text are identical.
- `compute-line-changes`: input `{ beforeLines, afterLines }`; returns
  `{ changes }` of whole-line `TextChange` objects in pre-change coordinates,
  as defined in `docs/design/multi-ide-marks-sync.md` §1.1. The algorithm
  trims the common prefix of both line arrays, then the common suffix of the
  remaining portions, diffs the middle by
  LCS, and groups each contiguous delete/insert run into one replacement hunk
  with `startCharacter: 0`, `endCharacter: 0`, `startLine` at the hunk start,
  and `endLine` at `startLine + removedLineCount`. Inserted text ends with
  `\n` when non-empty, otherwise is `""`. When both candidates of the LCS
  backtrace tie, deletion is chosen first. When
  `beforeMiddle.length * afterMiddle.length` exceeds `1,000,000`, the middle
  is emitted as one replacement hunk (all before lines removed, all after
  lines inserted).

### Edit transforms and mark commands

- `apply-text-changes-to-marks`: input `{ marks, changes, linesAfter }`;
  returns `{ marks }`. Applies the text-change rules in
  `docs/design/color-marking.md` §2, then drops marks whose `textHash` no
  longer matches `linesAfter`; adjacent separate blocks remain separate.
- `validate-marks-against-lines`: input `{ lines, marks }`; returns `{ marks }`
  keeping marks in input order whose range is within the document and whose
  stored `textHash` matches the recomputed hash.
- `normalize-marks`: input `{ lines, marks }`; returns `{ marks }`. Filters
  invalid ranges, sorts by `startLine` then `endLine`, does not verify hashes,
  preserves unchanged hashes, never merges adjacent marks, and resolves
  overlaps by keeping the earlier mark (same start line: shorter end line
  sorts first), trimming the overlapping head of the later mark and
  recomputing only that trimmed mark's hash, or dropping the later mark when
  fully covered.
- `apply-mark-state`: input
  `{ lines, marks, startLine, endLine, state, now, newIds }`; returns
  `{ marks }`. Empty `lines` yields `[]`. Stale marks are validated out first,
  the range is clamped to the document, and an empty clamped range returns the
  valid marks unchanged. If marks of the requested state already cover the
  whole clamped range without gaps, it is a no-op preserving ids, hashes, and
  timestamps and consuming no `newIds`. Otherwise every intersecting mark is
  cropped around the range: marks outside are unchanged; surviving pieces get
  fresh ids from `newId()`, keep `state` and `markedAt`, and get recomputed
  hashes (left piece before right piece, in input `marks` order). A new mark
  `{ id: newId(), startLine, endLine, state, textHash, markedAt: now }` is
  appended, then the result is normalized.
- `clear-marks-in-range`: input
  `{ lines, marks, startLine, endLine, newIds }`; returns `{ marks }`.
  Otherwise identical cropping and validation rules to `apply-mark-state`,
  except no new mark is appended; if no mark intersects the clamped range the
  valid marks are returned unchanged and no ids are consumed.

### Dirty draft lifecycle

- `create-mark-draft`: input `{ baselineMarks }`; returns `{ draft }` with
  marks copied in baseline order, `baseIds` = baseline ids, `localIds` empty.
- `apply-draft-changes`: input `{ draft, changes, linesAfter }`; returns
  `{ draft }` with marks transformed by `applyTextChangesToMarks`; both id
  sets unchanged.
- `mark-range-in-draft`: input
  `{ draft, lines, startLine, endLine, state, now, newIds }`; returns
  `{ draft }`. Marks come from `apply-mark-state`; then every id present after
  the command but absent from the previous draft marks is added to
  `localIds`; `baseIds` is unchanged.
- `clear-range-in-draft`: input
  `{ draft, lines, startLine, endLine, newIds }`; returns `{ draft }`. Same
  local-id recording around `clear-marks-in-range`; existing `localIds`
  entries stay recorded even if their marks disappear.
- `clear-all-in-draft`: input `{ draft }`; returns `{ draft }` with empty
  marks and unchanged `baseIds` and `localIds`.
- `merge-marks-on-save`: input `{ latestMarks, draft, savedLines }`; returns
  `{ marks }`. Draft marks survive when their id exists in `latestMarks` or is
  in `localIds`; latest marks whose id is in neither `baseIds` nor `localIds`
  are other-IDE additions. Draft marks are validated against `savedLines`
  first in draft order, then other-IDE marks in latest-file order; the two
  validated lists are concatenated and normalized. No ids are generated.

### Selection and path decisions

- `selection-to-line-range`: input
  `{ start: { line, character }, end: { line, character } }`; returns
  `{ range }` where `range` is `{ startLine, endLine }` or `null`. Reversed
  positions are normalized; an empty selection has no range; a selection
  ending at column 0 of a later line excludes that trailing line
  (`docs/design/color-marking.md` §4).
- `is-marks-storage-path`: input `{ relativePath }`; returns `{ result }`.
  `true` when the workspace-folder-relative POSIX path equals
  `.human-review-marker` or starts with `.human-review-marker/`; comparison is
  case-sensitive and directory-boundary aware.
- `is-path-at-or-under`: input `{ filePath, basePath }`; returns `{ result }`.
  `true` when `filePath` equals `basePath` or starts with `basePath/`.
- `map-relative-path-under-rename`: input
  `{ relativePath, oldRelativePath, newRelativePath }`; returns `{ result }`.
  An exact path match maps to `newRelativePath`; a path under
  `oldRelativePath/` maps to `newRelativePath/` plus the nested suffix; any
  other path yields `null`; matching is case-sensitive and
  directory-boundary aware.
- `should-prune-stale-marks`: input
  `{ relativePath, hasMarks, document?: { isDirty, bufferText, sourceText } }`;
  returns `{ result }`. `false` for marks storage paths or when `hasMarks` is
  `false`; `true` when no open `document` snapshot is supplied; with an open
  document, `true` only when `resolve-document-state` of that snapshot is
  `clean` (`docs/design/multi-ide-marks-sync.md` §2.6 and §2.7).

### Marks file parsing and serialization

- `parse-marks-file`: input `{ raw }`; returns `{ ok: true, file }` or
  `{ ok: false }`. The parser rejects invalid JSON, non-object roots,
  unsupported root properties (only `version` and `files` are allowed), a
  version other than `1`, and a non-object `files`. Malformed file entries,
  malformed marks, and marks whose `textHash` does not match
  `^sha256:[0-9a-f]{64}$` or whose `markedAt` is not a valid RFC 3339
  date-time are dropped silently. Valid marks are sorted by `startLine` then
  `endLine`; overlapping marks keep the earlier one and drop the later one;
  empty file entries are omitted.
- `serialize-marks-file`: input `{ file }`; returns `{ content }` with the
  canonical serialization defined in `spec/README.md` ("Canonical
  serialization" and "JSON string escaping") and the exact bytes pinned by
  `schema.json`.

## Running the vectors

The TypeScript conformance runner is
`integrations/vscode/test/vectors.test.ts` and runs as part of `npm test`. It
verifies the vectors against the reference implementation; it does not define
the behavior. Implementations should add their own thin runner that reads
every `*.json` in this directory, rejects an unknown `version` or `operation`,
dispatches to the corresponding pure function, and compares the result with
`expected`.

When adding cases, first determine the expected behavior from the normative
sources listed at the top of this file, then use the reference implementation
to generate candidate expected values and cross-check them; never treat
reference implementation output as the specification by itself. If the
implementation and the normative documents disagree, treat it as an
implementation bug, or amend the design/spec documents deliberately before
updating the vectors. Keep host-specific behavior out of these files.
