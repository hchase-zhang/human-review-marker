# Terminology

All design documents and guides use the terms in the table below and do not mix synonyms.

| Chinese term | English term | Refers to |
|---|---|---|
| **持久化`marks.json`文件** | **Persisted `marks.json`** | The `.human-review-marker/marks.json` file on disk, the persisted mark data shared by all IDE implementations. Where documents write just `marks.json`, it always means this on-disk file. |
| **内存mark草稿** | **In-memory mark draft** | Temporary mark state maintained in the current IDE process for unsaved files (abbreviated as "in-memory mark draft", not just "draft"). |
| **源文件** | **Persisted source file** | The code file persisted on disk (the reviewed file in the workspace, as saved; other IDEs update it when they save). Both computing `textHash` and determining whether a file is clean use the source file as the source of truth; individual lines are called "source file lines". |
| **buffer** | **Buffer** (Editor buffer) | The text currently displayed by the editor for the source file, which may include unsaved changes. In the clean state the buffer matches the source file; in the dirty state it differs from the source file. |
| **干净态** | **Clean state** | The buffer matches the source file and has no unsaved changes. |
| **脏态** | **Dirty state** | The buffer differs from the source file and has unsaved changes. |
