# Human Review Marker

English | [简体中文](README.zh-CN.md)

**Mark the code you've actually read.**

AI writes code faster than ever, so thorough review before pushing matters more
than ever. Human Review Marker helps reviewers personally walk through the code
and mark the lines they have actually read. When the code changes, those marks
fall away — keeping review progress clear and honest.

It is a VS Code extension built only on the standard VS Code extension API, so
the same build also works in VS Code-based IDEs such as CodeBuddy, Cursor,
Trae, VSCodium, and Windsurf.

- Two states: **Reviewed** (green) and **Question** (amber).
- Whole-line background, gutter icon, and overview ruler mark.
- Marks persist locally in `.human-review-marker/marks.json`.
- No telemetry, no network requests, no accounts.

## Install

- **Local VSIX (VS Code):** build the package from source (see
  [Development](#development)), then run:

  ```powershell
  code --install-extension .\human-review-marker-0.1.0.vsix
  ```

  Or use **Extensions** → `...` → **Install from VSIX...**.
- **CodeBuddy, Cursor, Trae, VSCodium, Windsurf, and other VS Code-based IDEs:**
  install the same VSIX via **Install from VSIX...**, or use the IDE's CLI if
  available (for example,
  `buddycn --install-extension .\human-review-marker-0.1.0.vsix`).

## Usage

1. Open a file inside a workspace folder.
2. Select the line(s) you want to mark.
3. Run a command from the editor context menu or the Command Palette:

| Command | Default shortcut | Effect |
|---|---|---|
| **Human Review Marker: Mark as Reviewed** | `Ctrl+Alt+R` (`Cmd+Alt+R` on macOS) | Sets the selected lines to Reviewed. |
| **Human Review Marker: Mark as Question** | `Ctrl+Alt+Q` (`Cmd+Alt+Q` on macOS) | Sets the selected lines to Question. |
| **Human Review Marker: Clear Marks in Selection** | `Ctrl+Alt+U` (`Cmd+Alt+U` on macOS) | Removes marks of either state from the selected lines. |
| **Human Review Marker: Clear All Marks in File** | — | Removes every mark in the current file. |

**Mark as Reviewed / Mark as Question** always set the selected lines to that
state. Marking over the other state replaces it; marking lines that already
have the same state is a no-op; adjacent marks of the same state merge.

**Clear Marks in Selection** removes marks of either state from the selected
lines. Marks that extend beyond the selection are cropped, and a mark that
spans the selection is split into two.

**Clear All Marks in File** removes every mark in the current file.

Shortcuts are active only while text is selected in an editor
(`editorHasSelection`). Change them in **Keyboard Shortcuts**
(`Preferences: Open Keyboard Shortcuts (JSON)`) by searching for
`reviewMarker`.

A selection ending at column 0 of a following line does not include that line.
Commands require a non-empty selection; running a mark or clear command with an
empty selection shows a warning and changes nothing.

## How changes are handled

Human Review Marker is deliberately honest about code changes: there is no
stale or "needs review" state. When marked content changes, the mark is removed
and the lines return to normal.

Each mark stores the SHA-256 hash of its marked lines, joined with `\n` and
with no trailing newline.

While a file is open:

- Inserting or deleting lines **above** or **below** a mark shifts the mark so
  it keeps pointing at the same reviewed lines.
- Adding whole lines after the end of the marked range keeps the mark; the new
  lines are not included. Pressing Enter at the end of the last marked line is
  an example.
- Inserting whole lines before the first marked line shifts the mark down.
- Any edit that touches a marked line — typing, splitting, deleting, pasting
  over, or formatting — removes the mark immediately. This applies to Question
  marks too.
- A full-document replacement (for example, some external reloads) removes
  every mark it overlaps.
- Undo (`Ctrl+Z`) does not restore a mark that was removed by an edit.

When a file changes while it is **not** tracked by the extension (for example,
it was edited on disk while closed and then reopened), every mark is verified
against the current file when the file is opened or saved. Any mark whose text
no longer matches at its recorded lines is removed. If VS Code is still running
and reloads an open document through incremental edits, marks follow the live
edit rules above; if the document was completely unloaded (for example, across
a restart) and lines were inserted above a mark, the mark is removed rather
than relocated. This is intentionally conservative: the extension never
silently shows changed code as reviewed.

The marks file is excluded from marking.

## Settings

| Setting | Default | Description |
|---|---|---|
| `reviewMarker.reviewedColor` | `rgba(46, 160, 67, 0.18)` | Background color for Reviewed lines (any CSS color). |
| `reviewMarker.questionColor` | `rgba(210, 153, 34, 0.22)` | Background color for Question lines (any CSS color). |
| `reviewMarker.showLineHighlights` | `true` | Show the full-line background highlight. |
| `reviewMarker.showGutterIcons` | `true` | Show check and question icons in the editor gutter. |

Example `.vscode/settings.json`:

```json
{
  "reviewMarker.reviewedColor": "rgba(46, 160, 67, 0.2)",
  "reviewMarker.questionColor": "rgba(210, 153, 34, 0.25)"
}
```

Overview ruler marks use the configured colors as well.

## Storage

Marks are stored locally, per workspace folder, in:

```
<workspaceFolder>/.human-review-marker/marks.json
```

The path is IDE-neutral, so plugins for other IDEs can read the same file
without depending on VS Code's `.vscode/` directory.

- Multi-root workspaces keep one file per workspace folder.
- File keys are workspace-folder-relative POSIX paths (`/` separated).
- The file is written with a short debounce and flushed during deactivation.
- The extension does no Git integration and never syncs or uploads the file.
  This repository's `.gitignore` ignores `.human-review-marker/`; add
  `.human-review-marker/marks.json` to your own `.gitignore` if needed.
- Format version 1 is documented by the JSON Schema at `spec/marks.schema.json`.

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

If the marks file cannot be parsed, the extension shows a warning and starts
with no marks for that workspace folder; the next save overwrites the file. If
it cannot be written, an error notification is shown and details are written to
the **Human Review Marker** output channel.

## Scope and limitations

Included:

- Mark selected line ranges as Reviewed or Question; clear marks in the
  selection or in the whole file.
- Configurable colors, line highlights, and gutter icons.
- Local persistence in `.human-review-marker/marks.json`, live shifting and
  invalidation on edits, verification on open/save, and mark migration on rename
  or removal on delete.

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
- Conflict handling when the same workspace folder is open in multiple editor
  windows or IDEs at once.
- Non-English UI strings (English only for now).

## Development

Requires Node.js 22.12+ or 24+.

```powershell
cd extensions/vscode
npm install
npm run compile           # typecheck + esbuild
npm test                  # Vitest unit tests
npm run test:integration  # isolated local VS Code instance (requires VS Code)
npm run watch             # rebuild on change
npm run package           # production build + VSIX package
```

- `npm run test:integration` launches your local VS Code with a temporary
  profile and workspace, verifies commands, persistence, edit shifting, and
  invalidation, then exits. Set `VSCODE_EXE` if VS Code is not in a standard
  install location.
- Debug in VS Code: open `extensions/vscode` as the workspace folder and press
  **F5** (launches an Extension Development Host with `--profile-temp`).
- Packaging runs `npm run build` (typecheck + minified bundle) via
  `vscode:prepublish` and writes `human-review-marker-0.1.0.vsix` to
  `extensions/vscode/`.

## Privacy

The extension contains no telemetry, analytics, or network code. It only reads
and writes `.human-review-marker/marks.json` inside the workspace folders you
open, plus its own bundled icons.

## License

MIT
