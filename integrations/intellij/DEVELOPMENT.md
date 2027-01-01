# Development & Technical Reference

## Install from source (ZIP)

Build the plugin package from source (see [Development](#development)), then install the generated ZIP into your IDE (replace `<version>` below with the release version):

- **IntelliJ IDEA, PyCharm, GoLand, WebStorm, and other IntelliJ Platform IDEs:** open **Settings** → **Plugins**, click the gear icon, choose **Install Plugin from Disk...**, and select `build/distributions/human-review-marker-<version>.zip`.

The same package works in every IDE built on the IntelliJ Platform because the plugin depends only on `com.intellij.modules.platform` and requires IntelliJ Platform 2024.2 or newer (`since-build="242"`).

## Development

Requires OpenJDK 21 (the build compiles against IntelliJ IDEA Community 2024.2 on Java 21). Run all commands in `integrations/intellij/`:

```powershell
cd integrations/intellij
./gradlew.bat test         # core, storage, vector, and platform tests (Windows)
./gradlew.bat runIde       # launch a sandbox IntelliJ IDEA 2024.2 with the plugin
./gradlew.bat buildPlugin  # package the plugin ZIP
```

On macOS/Linux use `./gradlew` instead of `./gradlew.bat`.

- `./gradlew.bat test` runs JUnit 5 tests: the cross-language vectors from `spec/vectors/`, core edge cases, storage/persistence tests, and in-process IntelliJ Platform tests. Run a single class with `./gradlew.bat test --tests "io.github.hchasezhang.humanreviewmarker.editor.DraftSessionTest"`.
- `./gradlew.bat runIde` starts a sandbox IDE (the IntelliJ Platform Gradle Plugin resolves the 2024.2 IDE) with the plugin installed for interactive checks.
- `./gradlew.bat buildPlugin` writes `build/distributions/human-review-marker-<version>.zip`. The archive contains only the compiled plugin JAR and its runtime libraries; repository documentation such as `README.md` and this `DEVELOPMENT.md` is not packaged. JetBrains Marketplace and the IDE Plugins dialog take the store overview from `<description>` and **What's New** from `<change-notes>` in `src/main/resources/META-INF/plugin.xml` (while `README.md` is what GitHub and VS Code-family marketplaces render).
- `./gradlew.bat verifyPluginStructure` validates `plugin.xml` and archive contents; `./gradlew.bat verifyPluginProjectConfiguration` checks the Gradle/plugin project setup. Run both alongside `test` before releasing.
- Gradle Wrapper pins Gradle 9.9.4 as required by IntelliJ Platform Gradle Plugin 2.20.x.

Project layout:

- `src/main/kotlin/.../core/`: pure mark logic with no IntelliJ API dependency (marks, edit shifting, dirty drafts, save merge, schema, hashing, selection, cleanup). Covered by `spec/vectors/` and unit tests.
- `src/main/kotlin/.../storage/`: serialized read-modify-write persistence and per-content-root store with atomic file replacement.
- `src/main/kotlin/.../editor/`: IntelliJ integration: project-level controller, decorations, actions, draft session, text-change coordinate conversion, and editor/VFS event wiring.
- `src/main/kotlin/.../Paths.kt`: path normalization and content-root-relative POSIX path mapping.
- `src/main/resources/META-INF/plugin.xml`: plugin descriptor, Marketplace/IDE store description and change notes, actions, shortcuts, project service, and startup activity.
- `assets/icons/` (repository root): shared plugin logo and gutter icons. The Gradle `processResources` task copies `plugin-icon.svg` to `META-INF/pluginIcon.svg` and `check.svg`/`question.svg` to `icons/`. Keep `plugin-icon.svg` and the VS Code `plugin-icon.png` visually consistent when updating the brand mark.

Runtime note: the plugin is compiled with Kotlin 2.5, while IntelliJ Platform 2024.2 bundles Kotlin stdlib 1.9. `gradle.properties` sets `kotlin.stdlib.default.dependency=true` and `org.jetbrains.intellij.platform.useDefaultSandboxExclusions=false` so `kotlin-stdlib-2.5.0.jar` is bundled and used on every supported IDE version. Keep both settings when changing Kotlin versions.

## Publishing to JetBrains Marketplace

The plugin is published on JetBrains Marketplace as plugin ID `37883` (`io.github.hchasezhang.humanreviewmarker`, vendor `hchase-zhang`), shared by all IntelliJ Platform IDEs.

1. **Sync user-facing store copy in `plugin.xml` and `README.md` together (easy to forget — `README.md` is never read by the IntelliJ store or IDE Overview):**
   - Both the JetBrains Marketplace description and the IDE's **Settings → Plugins → Overview** tab read `<description>` from `src/main/resources/META-INF/plugin.xml` inside the uploaded ZIP (`README.md` is not even packaged). Changing `README.md` alone never updates the store page or IDE Overview.
   - Whenever release copy or features change (or on every release), update `integrations/intellij/README.md` and `plugin.xml` `<description>` in the same change so they stay consistent, and write `<change-notes>` when there are notes worth publishing (optional: omit the `<change-notes>` tag entirely when intentionally left blank, as in `0.2.1` — never leave placeholder or "省略" text, and do not repeat the version number prefix).
   - `<description>` layout convention: English body first, then Simplified Chinese below (separated by plain `<p><b>简体中文</b></p>`), content aligned with `README.md`'s body sections; first 40 plain-text characters must be an English summary.
   - Use only external `https://...` links (`<a href="https://...">`, which work in both the web store and the IDE panel via the external browser) and basic HTML tags (`<p>`, `<b>`, `<ul>`/`<ol>`, `<li>`, `<code>`, `<i>`); render table rows as list items. Do **not** include README's `English | 简体中文` switcher bar, `<a id="...">`, or `href="#..."` in-page anchors (IDE Overview intercepts link clicks with `BrowserUtil.browse` instead of scrolling).
2. Bump `version` in `build.gradle.kts` for every upload: Marketplace rejects a version number that already exists (`0.1.0` through `0.2.1` are already published). `patchPluginXml` injects `project.version` into `<version>` and keeps `since-build="242"` from `plugin.xml`. Commit and push `main` and the `intellij-v<version>` tag so GitHub `blob/main` links in store text/README point to current content.
3. Run `./gradlew.bat clean test buildPlugin verifyPluginStructure verifyPluginProjectConfiguration` (`clean` removes stale ZIPs in `build/distributions/` so only the new ZIP is present), smoke-test the generated `build/distributions/human-review-marker-<version>.zip` in a real IDE (check both Overview and What's New) before uploading, and inspect `<description>`/`<version>` inside the JAR's `META-INF/plugin.xml`.
4. Upload either from the plugin's **Upload Update** page on plugins.jetbrains.com or with `./gradlew.bat publishPlugin` after setting `PUBLISH_TOKEN` to a Marketplace permanent token in the environment. Upload a normal (non-hidden) update unless you intentionally want to stage a hidden version.
5. After upload, verify **Versions** and **General Information** on Marketplace:
   - Compatibility range should start at `2024.2` / `242.0` with no upper bound (`until` unset). If Marketplace shows an older manual compatibility override, clear it so the package's `since-build` applies.
   - Description source should stay set to `plugin.xml` (`preserveUIEdits` is `false`, so uploading replaces UI-edited descriptions with `<description>` from the new package). The store overview (both on the Marketplace website and in the IDE Plugins dialog) and **What's New** come from `<description>` and `<change-notes>` in `plugin.xml`, not from `README.md`.
   - `<description>` is intentionally bilingual (English first per Marketplace rules, Simplified Chinese below). Use external `https://...` links only and do not add in-page `#...` anchor links or `<a id="...">` jump bars: in the IDE Plugins Overview panel, descriptions render in Swing `JEditorPane` and link clicks open in the external browser instead of scrolling inside the pane.
   - Links under **Technical Information** (source code, bug tracker, documentation, license) and screenshots under **Media** are managed on Marketplace; keep them pointed to the current repository pages.

## How changes are handled

Human Review Marker has no stale or "needs review" state. Every mark stores a SHA-256 hash of its marked lines and is shown only while the current buffer lines still match it.

- While a file has unsaved changes (**dirty state**), edits and mark/clear commands only update this IDE's **in-memory mark draft** and leave `marks.json` untouched. Saving merges the draft into `marks.json`.
- Inserting or deleting lines around a mark shifts it; any edit touching a marked line removes that mark.
- Returning to the saved content (undo/redo, revert, external reload) or closing the editor without saving discards the draft.
- Clean or unopened files follow external `marks.json` changes. When a source file is edited, deleted, or renamed outside the IDE, stale or orphaned marks are cleaned up.
- Renaming a file inside the IDE migrates its marks together with any unsaved draft; deleting it removes them. An external rename removes the old path entries instead of moving them.

Further reading:

- [User guide](../../docs/guides/user-guide.md)
- Design contracts: [color-marking.md](../../docs/design/color-marking.md),
  [multi-ide-marks-sync.md](../../docs/design/multi-ide-marks-sync.md), and
  [terminology.md](../../docs/design/terminology.md)

## Storage

Marks are stored locally, per project content root, in:

```text
<contentRoot>/.human-review-marker/marks.json
```

The path is IDE-neutral, so plugins for other IDEs can read the same file without depending on IDE-specific directories.

- Multi-content-root projects keep one file per content root. Files outside any content root are skipped.
- File keys are content-root-relative POSIX paths (`/` separated).
- All writes go through serialized read-modify-write transactions with atomic file replacement (a temporary file in the same directory, then rename over the target). If a save merge cannot be written immediately, the plugin retries in the background with backoff until it succeeds or the source file is deleted.
- The plugin does no Git integration and never syncs or uploads the file. This repository's `.gitignore` ignores `.human-review-marker/`; add `.human-review-marker/marks.json` to your own `.gitignore` if needed.
- Format version 1 is documented by the JSON Schema at [`spec/marks.schema.json`](../../spec/marks.schema.json). The marks file itself is excluded from marking.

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

`startLine` and `endLine` are 0-based and inclusive. `state` is `reviewed` or `question`. A file entry with no marks is removed from the file.

If `marks.json` is corrupt or cannot be written, details are logged to the IDE log, the file is left intact, and the plugin retries later without overwriting it with an empty file.

## Scope and limitations

Included:

- Mark selected line ranges as Reviewed or Question; clear marks in the selection or the whole file.
- Whole-line background highlights and gutter icons with light and dark palettes.
- Local persistence in `.human-review-marker/marks.json`, clean/dirty handling with save commit and background retry, multi-IDE sync, and cleanup after external source changes, deletions, and renames (IDE renames migrate marks; IDE deletes remove them).

Not included yet:

- File-level or folder-level review status, status bar coverage, next-mark navigation, and overview ruler marks.
- User-configurable mark colors (the palette adapts to light and dark themes with fixed values).
- Comments or notes on marks, review reports, and states beyond Reviewed/Question.
- Git integration or sharing marks between people.
- Remote or virtual documents, and files outside a project content root. Only local files inside a content root can be marked.
- Undo for marking or clearing commands.
- Non-English UI strings (English only for now).

## Privacy

The plugin contains no telemetry, analytics, or network code. It only reads and writes `.human-review-marker/marks.json` inside the content roots of the projects you open, plus its own bundled icons.
