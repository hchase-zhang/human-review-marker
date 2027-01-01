# Shared spec

This directory holds the IDE-neutral format definitions shared by every Human
Review Marker implementation.

## Files

- [`marks.schema.json`](marks.schema.json) — JSON Schema for
  `.human-review-marker/marks.json` (format version 1).
- [`vectors/README.md`](vectors/README.md) — behavior contract and
  cross-language test vectors (vector format version 1) covering hashing,
  document state, edit transforms, mark commands, selection ranges, path and
  cleanup decisions, drafts, save merging, and marks-file
  parsing/serialization.

## Storage contract

- **Location:** `<workspaceFolder>/.human-review-marker/marks.json` at the root
  of each workspace or project folder.
- **Encoding:** UTF-8 JSON. Line numbers are 0-based and inclusive.
- **File keys:** workspace-folder-relative POSIX paths (`/` separators);
  implementations must normalize platform path separators.
- **Line text extraction:** to produce the line array of a source file or
  buffer, strip one leading U+FEFF (BOM) if present and convert every CRLF or
  lone CR to LF; a BOM anywhere else is preserved. Split the normalized text on
  LF: empty text yields one empty line, and text ending in LF yields a trailing
  empty line. Clean/dirty comparison uses the same BOM and line-ending
  normalization on the two texts without splitting.
- **Text hash:** `sha256:<hex>` (64 lowercase hex digits) over the marked lines
  joined with `\n`, with no trailing newline, computed from the line text above
  as UTF-8 (per WHATWG UTF-8, each unpaired surrogate encodes as `U+FFFD`).
- **State:** `reviewed` or `question`.
- **Version:** currently `1`. Consumers should reject files whose `version`
  they do not support instead of guessing.
- **Parsing:** reject invalid JSON, non-object roots, unsupported root
  properties (only `version` and `files` are allowed), a `version` other than
  `1`, and a non-object `files`. Silently drop malformed file entries,
  malformed marks, values whose `textHash` does not match
  `^sha256:[0-9a-f]{64}$`, values whose `markedAt` is not a valid RFC 3339
  date-time, empty file entries, and later marks overlapping an earlier mark
  after sorting.
- **Canonical serialization:** sort file keys; omit file entries with no
  marks; sort each file's marks by `startLine` then `endLine`; emit mark fields
  in the order `id`, `startLine`, `endLine`, `state`, `textHash`, `markedAt`;
  use two-space indentation and a trailing newline. The exact byte sequence is
  part of the contract (see `spec/vectors/schema.json`).
- **JSON string escaping:** canonical output escapes `"` as `\"`, `\` as `\\`,
  and control characters U+0000–U+001F using `\b`, `\f`, `\n`, `\r`, `\t` for
  U+0008, U+000C, U+000A, U+000D, U+0009 and lowercase `\u00xx` for the rest.
  `/`, U+007F, and all non-ASCII characters are written as-is in UTF-8; unpaired
  UTF-16 surrogates are escaped as lowercase `\uXXXX` while valid surrogate
  pairs are written as-is in UTF-8; this matches JavaScript well-formed
  `JSON.stringify` output.
- **Local only:** the `.human-review-marker/` directory is ignored by this
  repository's `.gitignore` and is not synced or uploaded by any plugin.
