# User Guide

English | [简体中文](user-guide.zh-CN.md)

After installing Human Review Marker, open a local file inside a workspace, select one or more lines with the mouse, and **right-click** in the editor to see four menu items.

## Right-click menu

| Menu item | Default shortcut | Effect |
|---|---|---|
| **Mark as Reviewed** | `Ctrl+Alt+R` (macOS `Cmd+Alt+R`) | Marks the selected lines as **Reviewed**: green full-line highlight and a check icon in the gutter. |
| **Mark as Question** | `Ctrl+Alt+Q` (macOS `Cmd+Alt+Q`) | Marks the selected lines as **Question**: amber-yellow full-line highlight and a question-mark icon in the gutter. |
| **Clear Marks in Selection** | `Ctrl+Alt+U` (macOS `Cmd+Alt+U`) | Removes marks (green or yellow) from the selected lines, restoring the default uncolored state. |
| **Clear All Marks in File** | — | Removes all marks in the current file. |

Notes:

- `Mark as Reviewed`, `Mark as Question`, and `Clear Marks in Selection` require a text selection and are hidden otherwise. `Clear All Marks in File` works on the whole current file without a selection.
- Re-marking a range that already has the same state does nothing; marking with the other state replaces the previous state.
- When clearing a selection, if a mark spans both sides of the selection, the selected part is cleared and the two remaining sides stay as two independent marks.
- Marks are stored only in the persisted `marks.json` file at `.human-review-marker/marks.json` in the current workspace.

## Clean state, dirty state, and saving

Each persisted source file is either in a **clean state** (the buffer matches the persisted source file) or a **dirty state** (the buffer has unsaved changes):

- **Clean state**: the editor shows marks from the persisted `marks.json`. Marking and clearing commands write directly to `marks.json`.
- **Dirty state**: the editor shows this IDE's **in-memory mark draft**. Edits and mark/clear commands only update the draft and do not write to `marks.json`, so other IDEs are unaffected. Saving the file merges the draft into the latest `marks.json` (re-reading it first and validating against the saved source lines) and then discards the draft.
- Returning the buffer to match the persisted source file without saving (undo/redo, revert, or external reload) or closing the editor discards the draft; `marks.json` is not changed.
- Unsaved changes in a file or directory renamed inside the IDE migrate together with this IDE's in-memory mark draft and are written to the new path on save; when a hot exit restores unsaved changes after an IDE restart, existing marks are aligned to the current buffer.

## How colors change when editing

- **Editing any line inside a marked block**: the whole mark becomes invalid and that section returns to uncolored.
- **Inserting or deleting whole lines above or below a marked block**: the mark's line numbers shift so the color stays attached to the same code.
- **Undo (`Ctrl+Z`) and redo (`Ctrl+Y`)**: they update the in-memory mark draft like any other edit. A mark removed by a saved edit does not come back when text is undone and saved again.
- **Editing a marked line while dirty**: the mark disappears from the in-memory mark draft immediately; saving commits that removal to `marks.json`.

## External changes and multiple IDEs

- **Another IDE saves `marks.json`**: clean files update immediately; dirty files keep their own in-memory mark draft until the next save or until the buffer returns to the clean state.
- **Another IDE saves the same source file**: the IDE shows its own conflict prompt (not plugin behavior). Follow the prompt to overwrite (which commits this IDE's draft) or discard (which returns the buffer to the persisted source file and discards the draft). After choosing discard, marks or clears made in this IDE's draft while unsaved are discarded as well; if writing the marks file temporarily fails on save, the extension retries the merge in the background, and the saved clean file keeps displaying the on-disk `marks.json` in the meantime.
- **A tool outside the IDE edits the persisted source file**: marks in clean or unopened files are checked against the current source lines and stale marks are removed from `marks.json`; dirty files wait until they return to the clean state or are saved.
- **A file or directory is deleted or renamed outside the IDE**: entries for the old path are removed from `marks.json`; an external rename does not move marks to the new path. Renaming or deleting inside the IDE still migrates marks on rename and removes them on delete.

## Common cases

- You can mark or clear marks even when the file has unsaved changes, but those changes live only in the current IDE's in-memory mark draft and are written to `marks.json` only after you save the file. If you close without saving or return the buffer to the original content, the draft is discarded.
- Two IDEs edit the same file at the same time: after one side saves first, saving from the other side shows the IDE's own conflict prompt (not plugin behavior). Follow the IDE's prompt to overwrite or discard as appropriate.
