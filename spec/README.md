# Shared spec

This directory holds the IDE-neutral format definitions shared by every Human
Review Marker implementation.

## Files

- [`marks.schema.json`](marks.schema.json) — JSON Schema for
  `.human-review-marker/marks.json` (format version 1).

## Storage contract

- **Location:** `<workspaceFolder>/.human-review-marker/marks.json` at the root
  of each workspace or project folder.
- **Encoding:** UTF-8 JSON. Line numbers are 0-based and inclusive.
- **File keys:** workspace-folder-relative POSIX paths (`/` separators);
  implementations must normalize platform path separators.
- **Text hash:** `sha256:<hex>` over the marked lines joined with `\n`, with no
  trailing newline. Compute it from UTF-8 line text with line endings removed.
- **State:** `reviewed` or `question`.
- **Version:** currently `1`. Consumers should reject files whose `version`
  they do not support instead of guessing.
- **Local only:** the `.human-review-marker/` directory is ignored by this
  repository's `.gitignore` and is not synced or uploaded by any plugin.
