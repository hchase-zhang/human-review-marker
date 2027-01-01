# Development & Technical Reference

## Install from source (VSIX)

Build the package from source (see [Development](#development)), then install
the generated VSIX into your IDE (replace `<version>` below with the release
version):

- **VS Code:**

  ```powershell
  code --install-extension .\human-review-marker-<version>.vsix
  ```

  Or use **Extensions** → `...` → **Install from VSIX...**.
- **CodeBuddy, Cursor, Trae, VSCodium, Windsurf, and other VS Code-based IDEs:**
  install the same VSIX via **Install from VSIX...**, or use the IDE's CLI if
  available (for example,
  `buddycn --install-extension .\human-review-marker-<version>.vsix`).

## Development

Requires Node.js 22.12+ or 24+. Run all commands in `integrations/vscode/`:

```powershell
cd integrations/vscode
npm install
npm run compile           # typecheck + esbuild
npm test                  # Vitest unit tests
npm run test:integration  # isolated local VS Code instance (requires VS Code)
npm run watch             # rebuild on change
npm run package           # production build + VSIX package
```

- `npm run test:integration` launches your local VS Code with a temporary
  profile and workspace, verifies commands, persistence and sync behavior, then
  exits. Set `VSCODE_EXE` if VS Code is not in a standard install location.
- The plugin icon and gutter icons are shared with other IDE integrations under
  `assets/icons/` at the repository root. The build scripts copy them into this
  folder (`icon.png`, `media/check.svg`, `media/question.svg`) via
  `scripts/sync-icons.js`; edit the files under `assets/icons/` rather than the
  generated copies.
- Debug in VS Code: open `integrations/vscode` as the workspace folder and press
  **F5** (launches an Extension Development Host with `--profile-temp`).
- Packaging runs `npm run build` (typecheck + minified bundle) via
  `vscode:prepublish` and writes `human-review-marker-<version>.vsix` to
  `integrations/vscode/`.

## How changes are handled

Human Review Marker has no stale or "needs review" state. Every mark stores a
SHA-256 hash of its marked lines and is shown only while the current buffer
lines still match it.

- While a file has unsaved changes (**dirty state**), edits and mark/clear
  commands only update this IDE's **in-memory mark draft** and leave
  `marks.json` untouched. Saving merges the draft into `marks.json`.
- Inserting or deleting lines around a mark shifts it; any edit touching a
  marked line removes that mark.
- Returning to the saved content (undo/redo, revert, external reload) or closing
  the editor without saving discards the draft.
- Clean or unopened files follow external `marks.json` changes. When a source
  file is edited, deleted, or renamed outside the IDE, stale or orphaned marks
  are cleaned up.
- Renaming a file inside the IDE migrates its marks; deleting it removes them.

Further reading:

- [User guide](../../docs/guides/user-guide.md)
- Design contracts: [color-marking.md](../../docs/design/color-marking.md),
  [multi-ide-marks-sync.md](../../docs/design/multi-ide-marks-sync.md), and
  [terminology.md](../../docs/design/terminology.md)

## Storage

Marks are stored locally, per workspace folder, in:

```text
<workspaceFolder>/.human-review-marker/marks.json
```

The path is IDE-neutral, so plugins for other IDEs can read the same file
without depending on VS Code's `.vscode/` directory.

- Multi-root workspaces keep one file per workspace folder.
- File keys are workspace-folder-relative POSIX paths (`/` separated).
- All writes update `marks.json` safely and atomically; pending writes are
  flushed during deactivation.
- The plugin does no Git integration and never syncs or uploads the file.
  This repository's `.gitignore` ignores `.human-review-marker/`; add
  `.human-review-marker/marks.json` to your own `.gitignore` if needed.
- Format version 1 is documented by the JSON Schema at
  [`spec/marks.schema.json`](../../spec/marks.schema.json). The marks file
  itself is excluded from marking.

Example:

```json
{
  "version": 1,
  "files": {
    "src/example.ts": {
      "marks": [
        {
          "id": "d4f1c2a0-6a0e-4d3d-9a1e-1c2b3a4d5e6f",
          "startLine": 10,
          "endLine": 15,
          "state": "reviewed",
          "textHash": "sha256:…",
          "markedAt": "2026-12-24T10:00:00.000Z"
        }
      ]
    }
  }
}
```

`startLine` and `endLine` are 0-based and inclusive. `state` is `reviewed` or
`question`. A file entry with no marks is removed from the file.

If the marks file is corrupt or cannot be written, details are logged to the
**Human Review Marker** output channel and the file is left intact.

## Scope and limitations

Included:

- Mark selected line ranges as Reviewed or Question; clear marks in the
  selection or in the whole file.
- Configurable colors, line highlights, and gutter icons.
- Local persistence in `.human-review-marker/marks.json`, clean/dirty handling
  with save commit, multi-IDE sync, and cleanup after external source changes,
  deletions, and renames (IDE renames migrate marks; IDE deletes remove them).

Not included yet:

- File-level or folder-level review status, Explorer badges, status bar
  coverage, next-mark navigation.
- Comments or notes on marks, review reports, and states beyond
  Reviewed/Question.
- Git integration or sharing marks between people.
- Remote or virtual documents, and files outside an open workspace folder. Only
  local `file` scheme documents inside a workspace folder can be marked;
  untitled editors and files outside a folder show a warning.
- Undo for marking or clearing commands.
- Non-English UI strings (English only for now).

## Privacy

The plugin contains no telemetry, analytics, or network code. It only reads
and writes `.human-review-marker/marks.json` inside the workspace folders you
open, plus its own bundled icons.
