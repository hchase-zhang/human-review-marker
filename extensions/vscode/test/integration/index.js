const vscode = require('vscode');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function waitFor(predicate, message, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  let lastError;
  while (Date.now() < deadline) {
    try {
      const value = await predicate();
      if (value) {
        return value;
      }
    } catch (error) {
      lastError = error;
    }
    await sleep(50);
  }
  throw new Error(`Timed out waiting for: ${message}${lastError ? ` (${lastError.message})` : ''}`);
}

async function runTests() {
  const workspaceFolder = vscode.workspace.workspaceFolders?.[0];
  assert.ok(workspaceFolder, 'expected an open workspace folder');
  const root = workspaceFolder.uri.fsPath;
  const marksPath = path.join(root, '.human-review-marker', 'marks.json');
  const samplePath = path.join(root, 'sample.ts');

  const readFileMarks = async () => {
    if (!fs.existsSync(marksPath)) {
      return [];
    }
    const parsed = JSON.parse(await fs.promises.readFile(marksPath, 'utf8'));
    return parsed.files?.['sample.ts']?.marks ?? [];
  };
  const readMarksRaw = async () => {
    if (!fs.existsSync(marksPath)) {
      return undefined;
    }
    return fs.promises.readFile(marksPath, 'utf8');
  };
  const computeLineHash = (text) =>
    'sha256:' + require('node:crypto').createHash('sha256').update(text, 'utf8').digest('hex');
  const writeMarksFile = async (files) => {
    await fs.promises.mkdir(path.dirname(marksPath), { recursive: true });
    await fs.promises.writeFile(
      marksPath,
      `${JSON.stringify({ version: 1, files }, null, 2)}\n`,
      'utf8',
    );
  };
  const waitMarks = (predicate, message) =>
    waitFor(
      async () => {
        const marks = await readFileMarks();
        return predicate(marks) ? marks : undefined;
      },
      message,
    );
  const readMarksFiles = async () => {
    if (!fs.existsSync(marksPath)) {
      return {};
    }
    const parsed = JSON.parse(await fs.promises.readFile(marksPath, 'utf8'));
    return parsed.files ?? {};
  };

  const document = await vscode.workspace.openTextDocument(samplePath);
  const editor = await vscode.window.showTextDocument(document);
  const selectLines = (targetEditor, startLine, endLine) => {
    const targetDocument = targetEditor.document;
    targetEditor.selection = new vscode.Selection(
      startLine,
      0,
      endLine,
      targetDocument.lineAt(endLine).text.length,
    );
  };
  const undoUntilClean = async (targetDocument) => {
    for (let attempt = 0; attempt < 10 && targetDocument.isDirty; attempt += 1) {
      await vscode.commands.executeCommand('undo');
      const deadline = Date.now() + 800;
      while (targetDocument.isDirty && Date.now() < deadline) {
        await sleep(25);
      }
    }
    assert.equal(targetDocument.isDirty, false, 'document should return to clean state after undo');
  };

  let marks;

  // Startup orphan scan removes entries whose source file no longer exists.
  await waitFor(
    async () => !(await readMarksFiles())['startup-missing/orphan.ts'],
    'startup orphan marks entry cleaned',
  );

  // 0. Mark lines 2-3 as Reviewed and check persistence.
  selectLines(editor, 2, 3);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  marks = await waitMarks((value) => value.length === 1, 'reviewed mark saved to disk');
  assert.equal(marks[0].startLine, 2);
  assert.equal(marks[0].endLine, 3);
  assert.equal(marks[0].state, 'reviewed');
  assert.match(marks[0].textHash, /^sha256:[0-9a-f]{64}$/);
  assert.equal(marks[0].textHash, 'sha256:' + require('node:crypto').createHash('sha256').update('const two = 2;\nconst three = 3;').digest('hex'));

  // 1. Mark as Question over the same range overrides the state.
  selectLines(editor, 2, 3);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  marks = await waitMarks(
    (value) => value.length === 1 && value[0].state === 'question',
    'question state saved to disk',
  );
  assert.equal(marks[0].startLine, 2);
  assert.equal(marks[0].endLine, 3);

  // 2. Clear Marks in Selection removes the marks in the selection.
  selectLines(editor, 2, 3);
  await vscode.commands.executeCommand('reviewMarker.clearSelectionMarks');
  marks = await waitMarks((value) => value.length === 0, 'mark removed from disk');
  assert.deepEqual(marks, []);

  // 3. Mark is idempotent; Clear selection splits marks and clears multiple marks.
  selectLines(editor, 1, 3);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  marks = await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 1 && value[0].endLine === 3,
    'mark lines 1-3 reviewed',
  );
  const firstId = marks[0].id;
  const firstMarkedAt = marks[0].markedAt;
  selectLines(editor, 1, 3);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await sleep(300);
  marks = await readFileMarks();
  assert.equal(marks.length, 1);
  assert.equal(marks[0].id, firstId);
  assert.equal(marks[0].markedAt, firstMarkedAt);
  selectLines(editor, 2, 2);
  await vscode.commands.executeCommand('reviewMarker.clearSelectionMarks');
  marks = await waitMarks(
    (value) =>
      value.length === 2 &&
      value[0].startLine === 1 &&
      value[0].endLine === 1 &&
      value[1].startLine === 3 &&
      value[1].endLine === 3,
    'clear selection splits a mark into two',
  );
  assert.equal(marks[0].state, 'reviewed');
  assert.equal(marks[1].state, 'reviewed');
  selectLines(editor, 0, 5);
  await vscode.commands.executeCommand('reviewMarker.clearSelectionMarks');
  marks = await waitMarks((value) => value.length === 0, 'clear selection removes all remaining marks');
  assert.deepEqual(marks, []);

  // 3b. Dirty edits and commands only update the in-memory mark draft.
  selectLines(editor, 1, 2);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 1 && value[0].endLine === 2,
    'baseline mark lines 1-2 saved',
  );
  const rawBeforeDirtyCommands = await readMarksRaw();
  await editor.edit((builder) => builder.insert(new vscode.Position(5, 0), '// dirty edit\n'));
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeDirtyCommands);
  selectLines(editor, 4, 4);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await sleep(200);
  assert.equal(await readMarksRaw(), rawBeforeDirtyCommands);
  selectLines(editor, 1, 1);
  await vscode.commands.executeCommand('reviewMarker.clearSelectionMarks');
  await sleep(200);
  assert.equal(await readMarksRaw(), rawBeforeDirtyCommands);
  await vscode.commands.executeCommand('reviewMarker.clearFileMarks');
  await sleep(200);
  assert.equal(await readMarksRaw(), rawBeforeDirtyCommands);
  await undoUntilClean(document);
  await sleep(100);
  assert.equal(await readMarksRaw(), rawBeforeDirtyCommands);
  marks = await readFileMarks();
  assert.equal(marks.length, 1);
  assert.equal(marks[0].startLine, 1);
  assert.equal(marks[0].endLine, 2);
  await vscode.commands.executeCommand('reviewMarker.clearFileMarks');
  await waitMarks((value) => value.length === 0, 'clean clear all still persists to disk');

  // 4. A dirty insertion above a mark is not written until save; saving commits
  //    the shifted draft mark.
  selectLines(editor, 2, 2);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  marks = await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 2 && value[0].endLine === 2,
    'single-line mark saved',
  );
  const originalHash = marks[0].textHash;
  const rawBeforeInsert = await readMarksRaw();
  await editor.edit((builder) => builder.insert(new vscode.Position(0, 0), '// inserted top\n'));
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeInsert);
  await document.save();
  marks = await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 3 && value[0].endLine === 3,
    'draft shift committed on save',
  );
  assert.equal(marks[0].textHash, originalHash);
  assert.equal(document.lineAt(3).text, 'const two = 2;');
  assert.equal(document.isDirty, false);

  // 5. Editing a marked line invalidates it in the draft; save commits the
  //    removal, and undoing the saved text must not revive the removed mark.
  const rawBeforeEdit = await readMarksRaw();
  await editor.edit((builder) => builder.replace(document.lineAt(3).range, 'const two = 22;'));
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeEdit);
  await document.save();
  marks = await waitMarks((value) => value.length === 0, 'stale mark removed on save');
  assert.deepEqual(marks, []);
  assert.equal(document.isDirty, false);
  await vscode.commands.executeCommand('undo');
  await waitFor(() => document.isDirty, 'undo makes the document dirty again');
  assert.equal(document.isDirty, true);
  assert.deepEqual(await readFileMarks(), []);
  assert.equal(document.lineAt(3).text, 'const two = 2;');
  await document.save();
  await sleep(300);
  assert.deepEqual(await readFileMarks(), []);
  assert.equal(document.lineAt(3).text, 'const two = 2;');
  await vscode.commands.executeCommand('redo');
  await waitFor(() => document.isDirty, 'redo makes the document dirty again');
  assert.equal(document.lineAt(3).text, 'const two = 22;');
  assert.deepEqual(await readFileMarks(), []);
  await document.save();
  await sleep(300);
  assert.deepEqual(await readFileMarks(), []);
  assert.equal(document.lineAt(3).text, 'const two = 22;');

  // 6. Multiple dirty insertions above a mark shift it on save.
  selectLines(editor, 1, 2);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  const batchBaseline = await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 1 && value[0].endLine === 2,
    'mark lines 1-2 saved',
  );
  const markHashBeforeBatch = batchBaseline[0].textHash;
  const rawBeforeBatch = await readMarksRaw();
  await editor.edit((builder) => builder.insert(new vscode.Position(0, 0), '// A\n// B\n'));
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeBatch);
  await document.save();
  marks = await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 3 && value[0].endLine === 4,
    'mark shifted by two lines on save',
  );
  assert.equal(marks[0].textHash, markHashBeforeBatch);
  assert.equal(document.lineAt(3).text, 'const zero = 0;');
  assert.equal(document.lineAt(4).text, 'const one = 1;');
  assert.equal(marks[0].state, 'reviewed');

  // 7. Clear all marks in the file while clean persists.
  await vscode.commands.executeCommand('reviewMarker.clearFileMarks');
  marks = await waitMarks((value) => value.length === 0, 'all marks cleared');
  assert.deepEqual(marks, []);

  // 8. Question marks are invalidated in the draft on dirty edits and removed on save.
  selectLines(editor, 3, 3);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await waitMarks(
    (value) => value.length === 1 && value[0].state === 'question' && value[0].startLine === 3,
    'question mark saved',
  );
  const rawBeforeQuestionEdit = await readMarksRaw();
  await editor.edit((builder) => builder.replace(document.lineAt(3).range, 'const zero = 999;'));
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeQuestionEdit);
  await document.save();
  marks = await waitMarks((value) => value.length === 0, 'question mark removed on save');
  assert.deepEqual(marks, []);

  // 9. Empty selection does nothing.
  editor.selection = new vscode.Selection(0, 0, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await sleep(300);
  assert.deepEqual(await readFileMarks(), []);

  // 9b. External marks.json changes update the cache; a draft created from the
  //     updated cache shifts an externally added mark and commits it on save.
  const linesBeforeExternalSync = document.getText().split('\n');
  assert.equal(linesBeforeExternalSync[4], 'const one = 1;');
  const externalSyncMark = {
    id: 'external-sync-mark',
    startLine: 4,
    endLine: 4,
    state: 'reviewed',
    textHash: computeLineHash(linesBeforeExternalSync[4]),
    markedAt: new Date().toISOString(),
  };
  await writeMarksFile({ 'sample.ts': { marks: [externalSyncMark] } });
  await sleep(700);
  const rawAfterExternalWrite = await readMarksRaw();
  await editor.edit((builder) => builder.insert(new vscode.Position(0, 0), '// external sync test\n'));
  await sleep(300);
  assert.equal(await readMarksRaw(), rawAfterExternalWrite);
  await document.save();
  marks = await waitMarks(
    (value) =>
      value.length === 1 &&
      value[0].id === 'external-sync-mark' &&
      value[0].startLine === 5 &&
      value[0].endLine === 5,
    'external mark shifted through the draft and committed on save',
  );
  assert.equal(marks[0].textHash, externalSyncMark.textHash);
  assert.equal(document.lineAt(5).text, 'const one = 1;');
  await vscode.commands.executeCommand('reviewMarker.clearFileMarks');
  await waitMarks((value) => value.length === 0, 'external mark cleared');
  const rawAfterOwnWrite = await readMarksRaw();
  await sleep(400);
  assert.equal(await readMarksRaw(), rawAfterOwnWrite);

  // 9c. External deletion of marks.json while dirty keeps the draft; the
  //     deleted base mark is not revived on save while local marks are written.
  const linesBeforeDeleteSync = document.getText().split('\n');
  const externalDeletedMark = {
    id: 'external-deleted-mark',
    startLine: 5,
    endLine: 5,
    state: 'reviewed',
    textHash: computeLineHash(linesBeforeDeleteSync[5]),
    markedAt: new Date().toISOString(),
  };
  await writeMarksFile({ 'sample.ts': { marks: [externalDeletedMark] } });
  await sleep(700);
  await editor.edit((builder) => builder.insert(new vscode.Position(0, 0), '// delete sync test\n'));
  await sleep(200);
  await fs.promises.rm(marksPath);
  await sleep(500);
  assert.equal(await readMarksRaw(), undefined);
  selectLines(editor, 4, 4);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await sleep(300);
  assert.equal(await readMarksRaw(), undefined);
  await document.save();
  marks = await waitMarks(
    (value) =>
      value.length === 1 &&
      value[0].state === 'question' &&
      value[0].startLine === 4 &&
      value[0].endLine === 4,
    'local dirty mark committed after external marks file deletion',
  );
  assert.equal(marks[0].textHash, computeLineHash('// inserted top'));
  await vscode.commands.executeCommand('reviewMarker.clearFileMarks');
  await waitMarks((value) => value.length === 0, 'marks cleared after external deletion test');

  // 10. External changes while the editor is closed: a marked line edited on disk
  //     must not stay marked, whether VS Code reloads the open document or the
  //     extension validates it when reopened.
  selectLines(editor, 3, 3);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 3 && value[0].endLine === 3,
    'mark line 3 saved before close test',
  );
  await vscode.commands.executeCommand('workbench.action.files.saveAll');
  await vscode.commands.executeCommand('workbench.action.closeAllEditors');
  const diskText = await fs.promises.readFile(samplePath, 'utf8');
  const editedOnDisk = `// external top line\n${diskText.replace('const zero = 0;', 'const zero = 999;')}`;
  await fs.promises.writeFile(samplePath, editedOnDisk, 'utf8');
  const reopened = await vscode.workspace.openTextDocument(samplePath);
  const reopenedEditor = await vscode.window.showTextDocument(reopened);
  marks = await waitMarks((value) => value.length === 0, 'mark removed after marked line changed on disk');
  assert.deepEqual(marks, []);

  // 11. External insertion above a mark while closed: the mark is removed
  //     without guessing a new line number.
  selectLines(reopenedEditor, 1, 1);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitMarks(
    (value) => value.length === 1 && value[0].startLine === 1 && value[0].endLine === 1,
    'mark line 1 saved before external insertion test',
  );
  await vscode.commands.executeCommand('workbench.action.files.saveAll');
  await vscode.commands.executeCommand('workbench.action.closeAllEditors');
  const diskTextBeforeInsert = await fs.promises.readFile(samplePath, 'utf8');
  await fs.promises.writeFile(samplePath, `// another external top line\n${diskTextBeforeInsert}`, 'utf8');
  const reopenedAgain = await vscode.workspace.openTextDocument(samplePath);
  const reopenedAgainEditor = await vscode.window.showTextDocument(reopenedAgain);
  await waitMarks((value) => value.length === 0, 'mark removed after external insertion above');
  assert.equal(reopenedAgain.lineAt(2).text, '// delete sync test');

  // 12. An external rewrite of a marked line in an open clean document removes
  //     the stale mark automatically.
  const markedLineIndex = reopenedAgain
    .getText()
    .split('\n')
    .indexOf('const one = 1;');
  assert.ok(markedLineIndex >= 0, 'expected the one line in the reopened document');
  selectLines(reopenedAgainEditor, markedLineIndex, markedLineIndex);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitMarks(
    (value) =>
      value.length === 1 &&
      value[0].startLine === markedLineIndex &&
      value[0].endLine === markedLineIndex,
    'mark saved before external source rewrite',
  );
  const diskBeforeRewrite = await fs.promises.readFile(samplePath, 'utf8');
  await fs.promises.writeFile(samplePath, diskBeforeRewrite.replace('const one = 1;', 'const one = 111;'), 'utf8');
  await waitMarks((value) => value.length === 0, 'mark removed after open clean source rewrite');
  await waitFor(
    () => reopenedAgain.getText().includes('const one = 111;'),
    'open document reloaded the external rewrite',
  );

  // 13. An external insertion above a mark in an open clean document removes the
  //     mark instead of shifting it.
  await waitFor(() => !reopenedAgain.isDirty, 'document clean before external insertion test');
  const insertionLineIndex = reopenedAgain
    .getText()
    .split('\n')
    .indexOf('const one = 111;');
  assert.ok(insertionLineIndex >= 0, 'expected the rewritten line in the document');
  selectLines(reopenedAgainEditor, insertionLineIndex, insertionLineIndex);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitMarks(
    (value) =>
      value.length === 1 &&
      value[0].startLine === insertionLineIndex &&
      value[0].endLine === insertionLineIndex,
    'mark saved before external insertion in open document',
  );
  const diskBeforeOpenInsert = await fs.promises.readFile(samplePath, 'utf8');
  await fs.promises.writeFile(
    samplePath,
    `// external insert before marked\n${diskBeforeOpenInsert}`,
    'utf8',
  );
  await waitMarks((value) => value.length === 0, 'mark removed after external insertion above');
  await waitFor(
    () => reopenedAgain.getText().startsWith('// external insert before marked\n'),
    'open document reloaded the external insertion',
  );

  // 14. A dirty open document freezes stale-mark pruning until it returns to a
  //     clean state.
  await waitFor(() => !reopenedAgain.isDirty, 'document clean before dirty freeze test');
  const frozenLineIndex = reopenedAgain
    .getText()
    .split('\n')
    .indexOf('const one = 111;');
  assert.ok(frozenLineIndex >= 0, 'expected the marked line for dirty freeze test');
  selectLines(reopenedAgainEditor, frozenLineIndex, frozenLineIndex);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitMarks(
    (value) =>
      value.length === 1 &&
      value[0].startLine === frozenLineIndex &&
      value[0].endLine === frozenLineIndex,
    'mark saved before dirty freeze test',
  );
  const rawBeforeDirtyFreeze = await readMarksRaw();
  await reopenedAgainEditor.edit((builder) =>
    builder.replace(reopenedAgain.lineAt(0).range, '// dirty local change'),
  );
  await waitFor(() => reopenedAgain.isDirty, 'document is dirty before external source edit');
  const diskBeforeDirtyExternal = await fs.promises.readFile(samplePath, 'utf8');
  await fs.promises.writeFile(
    samplePath,
    diskBeforeDirtyExternal.replace('const one = 111;', 'const one = 222;'),
    'utf8',
  );
  await sleep(600);
  assert.equal(await readMarksRaw(), rawBeforeDirtyFreeze);
  await vscode.commands.executeCommand('workbench.action.files.revert');
  await waitFor(() => !reopenedAgain.isDirty, 'revert returns the document to clean state');
  await waitMarks(
    (value) => value.length === 0,
    'frozen mark pruned after returning to clean state',
  );

  // 15. Source edits to files without marks leave marks.json untouched.
  const unmarkedSourcePath = path.join(root, 'unmarked.ts');
  await fs.promises.writeFile(unmarkedSourcePath, 'const value = 1;\n', 'utf8');
  const rawBeforeUnmarkedEdit = await readMarksRaw();
  await fs.promises.writeFile(unmarkedSourcePath, 'const value = 2;\n', 'utf8');
  await sleep(500);
  assert.equal(await readMarksRaw(), rawBeforeUnmarkedEdit);

  // 16. Externally deleting a marked source file removes its marks entry.
  const externalDeletePath = path.join(root, 'external-delete.ts');
  await fs.promises.writeFile(
    externalDeletePath,
    'const alpha = 1;\nconst beta = 2;\n',
    'utf8',
  );
  const externalDeleteDocument = await vscode.workspace.openTextDocument(externalDeletePath);
  const externalDeleteEditor = await vscode.window.showTextDocument(externalDeleteDocument);
  selectLines(externalDeleteEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitFor(
    async () => ((await readMarksFiles())['external-delete.ts']?.marks?.length ?? 0) === 1,
    'external delete mark saved',
  );
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  await fs.promises.rm(externalDeletePath);
  await waitFor(
    async () => !(await readMarksFiles())['external-delete.ts'],
    'marks entry removed after external source deletion',
  );

  // 17. External rename only cleans the old path; the new path gets no marks.
  const externalRenamePath = path.join(root, 'external-rename.ts');
  await fs.promises.writeFile(externalRenamePath, 'const renamed = 1;\n', 'utf8');
  const externalRenameDocument = await vscode.workspace.openTextDocument(externalRenamePath);
  const externalRenameEditor = await vscode.window.showTextDocument(externalRenameDocument);
  selectLines(externalRenameEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitFor(
    async () => ((await readMarksFiles())['external-rename.ts']?.marks?.length ?? 0) === 1,
    'external rename mark saved',
  );
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  const externalRenamedPath = path.join(root, 'external-renamed.ts');
  await fs.promises.rename(externalRenamePath, externalRenamedPath);
  await waitFor(
    async () => {
      const files = await readMarksFiles();
      return !files['external-rename.ts'] && !files['external-renamed.ts'];
    },
    'marks entry cleaned after external rename without migrating',
  );

  // 18. Externally deleting a directory cleans entries under that prefix.
  const externalDirectoryPath = path.join(root, 'external-dir');
  const externalNestedDirectoryPath = path.join(externalDirectoryPath, 'nested');
  await fs.promises.mkdir(externalNestedDirectoryPath, { recursive: true });
  await fs.promises.writeFile(path.join(externalDirectoryPath, 'a.ts'), 'const a = 1;\n', 'utf8');
  await fs.promises.writeFile(
    path.join(externalNestedDirectoryPath, 'b.ts'),
    'const b = 2;\n',
    'utf8',
  );
  const filesBeforeDirectoryMarks = await readMarksFiles();
  await writeMarksFile({
    ...filesBeforeDirectoryMarks,
    'external-dir/a.ts': {
      marks: [
        {
          id: 'dir-a',
          startLine: 0,
          endLine: 0,
          state: 'reviewed',
          textHash: computeLineHash('const a = 1;'),
          markedAt: new Date().toISOString(),
        },
      ],
    },
    'external-dir/nested/b.ts': {
      marks: [
        {
          id: 'dir-b',
          startLine: 0,
          endLine: 0,
          state: 'reviewed',
          textHash: computeLineHash('const b = 2;'),
          markedAt: new Date().toISOString(),
        },
      ],
    },
  });
  await sleep(700);
  await fs.promises.rm(externalDirectoryPath, { recursive: true, force: true });
  await waitFor(
    async () => {
      const files = await readMarksFiles();
      return !files['external-dir/a.ts'] && !files['external-dir/nested/b.ts'];
    },
    'marks entries removed after external directory deletion',
  );

  // 19. IDE rename migrates marks to the new path.
  const ideRenamePath = path.join(root, 'ide-rename.ts');
  await fs.promises.writeFile(ideRenamePath, 'const moved = 1;\n', 'utf8');
  const ideRenameDocument = await vscode.workspace.openTextDocument(ideRenamePath);
  const ideRenameEditor = await vscode.window.showTextDocument(ideRenameDocument);
  selectLines(ideRenameEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  const ideRenameMarks = await waitFor(
    async () => {
      const entry = (await readMarksFiles())['ide-rename.ts'];
      return entry?.marks?.length === 1 ? entry.marks : undefined;
    },
    'IDE rename baseline mark saved',
  );
  const ideRenameMarkId = ideRenameMarks[0].id;
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  const ideRenamedPath = path.join(root, 'ide-renamed.ts');
  const ideRenameEdit = new vscode.WorkspaceEdit();
  ideRenameEdit.renameFile(vscode.Uri.file(ideRenamePath), vscode.Uri.file(ideRenamedPath));
  assert.equal(await vscode.workspace.applyEdit(ideRenameEdit), true);
  await waitFor(
    async () => {
      const files = await readMarksFiles();
      return (
        !files['ide-rename.ts'] &&
        files['ide-renamed.ts']?.marks?.length === 1 &&
        files['ide-renamed.ts'].marks[0].id === ideRenameMarkId
      );
    },
    'IDE rename migrated marks to the new path',
  );

  // 20. IDE delete removes the marks entry for the deleted file.
  const ideDeletePath = path.join(root, 'ide-delete.ts');
  await fs.promises.writeFile(ideDeletePath, 'const gone = 1;\n', 'utf8');
  const ideDeleteDocument = await vscode.workspace.openTextDocument(ideDeletePath);
  const ideDeleteEditor = await vscode.window.showTextDocument(ideDeleteDocument);
  selectLines(ideDeleteEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitFor(
    async () => ((await readMarksFiles())['ide-delete.ts']?.marks?.length ?? 0) === 1,
    'IDE delete baseline mark saved',
  );
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  const ideDeleteEdit = new vscode.WorkspaceEdit();
  ideDeleteEdit.deleteFile(vscode.Uri.file(ideDeletePath));
  assert.equal(await vscode.workspace.applyEdit(ideDeleteEdit), true);
  await waitFor(
    async () => !(await readMarksFiles())['ide-delete.ts'],
    'marks entry removed after IDE delete',
  );

  // 21. Clearing all marks while dirty only clears the draft; saving commits
  //     the empty marks for that file.
  const dirtyClearPath = path.join(root, 'dirty-clear.ts');
  await fs.promises.writeFile(dirtyClearPath, 'const keep = 1;\nconst edit = 2;\n', 'utf8');
  const dirtyClearDocument = await vscode.workspace.openTextDocument(dirtyClearPath);
  const dirtyClearEditor = await vscode.window.showTextDocument(dirtyClearDocument);
  selectLines(dirtyClearEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitFor(
    async () => ((await readMarksFiles())['dirty-clear.ts']?.marks?.length ?? 0) === 1,
    'dirty clear baseline mark saved',
  );
  const rawBeforeDirtyClear = await readMarksRaw();
  await dirtyClearEditor.edit((builder) =>
    builder.replace(dirtyClearDocument.lineAt(1).range, 'const edit = 22;'),
  );
  await waitFor(() => dirtyClearDocument.isDirty, 'dirty clear document is dirty');
  assert.equal(await readMarksRaw(), rawBeforeDirtyClear);
  await vscode.commands.executeCommand('reviewMarker.clearFileMarks');
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeDirtyClear);
  await dirtyClearDocument.save();
  await waitFor(
    async () => !(await readMarksFiles())['dirty-clear.ts'],
    'dirty clear file marks committed on save',
  );
  assert.equal(dirtyClearDocument.isDirty, false);
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');

  // 22. Renaming an open dirty file in the IDE migrates the draft and commits
  //     shifted and locally added marks to the new path.
  const dirtyRenamePath = path.join(root, 'dirty-rename.ts');
  const dirtyRenamedPath = path.join(root, 'dirty-renamed.ts');
  await fs.promises.writeFile(
    dirtyRenamePath,
    ['l0', 'l1', 'l2', 'l3', 'l4', 'l5', ''].join('\n'),
    'utf8',
  );
  const dirtyRenameDoc = await vscode.workspace.openTextDocument(dirtyRenamePath);
  const dirtyRenameEditor = await vscode.window.showTextDocument(dirtyRenameDoc);
  selectLines(dirtyRenameEditor, 2, 2);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitFor(
    async () => ((await readMarksFiles())['dirty-rename.ts']?.marks?.length ?? 0) === 1,
    'dirty rename reviewed mark saved',
  );
  selectLines(dirtyRenameEditor, 4, 4);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  const dirtyRenameBaseline = await waitFor(
    async () => {
      const entry = (await readMarksFiles())['dirty-rename.ts'];
      return entry?.marks?.length === 2 ? entry.marks : undefined;
    },
    'dirty rename baseline marks saved',
  );
  const dirtyRenameReviewedId = dirtyRenameBaseline.find((mark) => mark.state === 'reviewed').id;
  const dirtyRenameQuestionId = dirtyRenameBaseline.find((mark) => mark.state === 'question').id;
  await dirtyRenameEditor.edit((builder) =>
    builder.insert(new vscode.Position(0, 0), '// dirty top\n'),
  );
  await waitFor(() => dirtyRenameDoc.isDirty, 'dirty rename document is dirty');
  const rawBeforeDirtyRenameLocal = await readMarksRaw();
  selectLines(dirtyRenameEditor, 6, 6);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await sleep(250);
  assert.equal(await readMarksRaw(), rawBeforeDirtyRenameLocal);
  const dirtyRenameEdit = new vscode.WorkspaceEdit();
  dirtyRenameEdit.renameFile(vscode.Uri.file(dirtyRenamePath), vscode.Uri.file(dirtyRenamedPath));
  assert.equal(await vscode.workspace.applyEdit(dirtyRenameEdit), true);
  const dirtyRenamedDoc = await vscode.workspace.openTextDocument(vscode.Uri.file(dirtyRenamedPath));
  await vscode.window.showTextDocument(dirtyRenamedDoc);
  assert.equal(dirtyRenamedDoc.isDirty, true, 'renamed dirty document keeps unsaved changes');
  await dirtyRenamedDoc.save();
  await waitFor(
    async () => {
      const files = await readMarksFiles();
      const marks = files['dirty-renamed.ts']?.marks ?? [];
      if (files['dirty-rename.ts'] || marks.length !== 3) {
        return false;
      }
      const reviewed = marks.find((mark) => mark.id === dirtyRenameReviewedId);
      const question = marks.find((mark) => mark.id === dirtyRenameQuestionId);
      const local = marks.find(
        (mark) =>
          mark.id !== dirtyRenameReviewedId &&
          mark.id !== dirtyRenameQuestionId &&
          mark.state === 'question' &&
          mark.startLine === 6 &&
          mark.endLine === 6,
      );
      return (
        reviewed?.startLine === 3 &&
        reviewed.endLine === 3 &&
        reviewed.state === 'reviewed' &&
        question?.startLine === 5 &&
        question.endLine === 5 &&
        question.state === 'question' &&
        local?.textHash === computeLineHash('l5')
      );
    },
    'renamed dirty draft marks committed to new path',
    5000,
  );
  assert.equal(dirtyRenamedDoc.lineAt(3).text, 'l2');
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  await fs.promises.rm(dirtyRenamedPath, { force: true });
  {
    const files = await readMarksFiles();
    delete files['dirty-rename.ts'];
    delete files['dirty-renamed.ts'];
    await writeMarksFile(files);
  }
  await sleep(300);

  // 22b. Renaming a directory containing an open dirty file migrates its draft.
  const dirtyDirPath = path.join(root, 'dirty-dir');
  const dirtyDirRenamedPath = path.join(root, 'dirty-dir-renamed');
  await fs.promises.mkdir(dirtyDirPath, { recursive: true });
  await fs.promises.writeFile(
    path.join(dirtyDirPath, 'inner.ts'),
    ['d0', 'd1', 'd2', 'd3', ''].join('\n'),
    'utf8',
  );
  const dirtyDirDoc = await vscode.workspace.openTextDocument(path.join(dirtyDirPath, 'inner.ts'));
  const dirtyDirEditor = await vscode.window.showTextDocument(dirtyDirDoc);
  selectLines(dirtyDirEditor, 1, 1);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  const dirtyDirBaseline = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['dirty-dir/inner.ts']?.marks ?? [];
      return marks.length === 1 ? marks : undefined;
    },
    'dirty directory baseline mark saved',
  );
  const dirtyDirBaselineId = dirtyDirBaseline[0].id;
  await dirtyDirEditor.edit((builder) =>
    builder.insert(new vscode.Position(0, 0), '// dir dirty\n'),
  );
  await waitFor(() => dirtyDirDoc.isDirty, 'dirty directory document is dirty');
  selectLines(dirtyDirEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await sleep(200);
  const dirtyDirEdit = new vscode.WorkspaceEdit();
  dirtyDirEdit.renameFile(vscode.Uri.file(dirtyDirPath), vscode.Uri.file(dirtyDirRenamedPath));
  assert.equal(await vscode.workspace.applyEdit(dirtyDirEdit), true);
  const dirtyDirRenamedDoc = await vscode.workspace.openTextDocument(
    path.join(dirtyDirRenamedPath, 'inner.ts'),
  );
  await vscode.window.showTextDocument(dirtyDirRenamedDoc);
  assert.equal(dirtyDirRenamedDoc.isDirty, true, 'renamed directory child keeps unsaved changes');
  await dirtyDirRenamedDoc.save();
  await waitFor(
    async () => {
      const files = await readMarksFiles();
      const marks = files['dirty-dir-renamed/inner.ts']?.marks ?? [];
      if (files['dirty-dir/inner.ts'] || marks.length !== 2) {
        return false;
      }
      const reviewed = marks.find((mark) => mark.id === dirtyDirBaselineId);
      const question = marks.find(
        (mark) =>
          mark.id !== dirtyDirBaselineId &&
          mark.state === 'question' &&
          mark.startLine === 0 &&
          mark.endLine === 0,
      );
      return (
        reviewed?.startLine === 2 &&
        reviewed.endLine === 2 &&
        reviewed.state === 'reviewed' &&
        question?.textHash === computeLineHash('// dir dirty')
      );
    },
    'renamed directory dirty draft committed under new prefix',
    5000,
  );
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  await fs.promises.rm(dirtyDirRenamedPath, { recursive: true, force: true });
  await fs.promises.rm(dirtyDirPath, { recursive: true, force: true });
  {
    const files = await readMarksFiles();
    delete files['dirty-dir/inner.ts'];
    delete files['dirty-dir-renamed/inner.ts'];
    await writeMarksFile(files);
  }
  await sleep(300);

  // 23. Partial clears and partial state changes from another IDE are respected
  //     when this side saves a dirty draft that still holds the old block.
  const multiPartialPath = path.join(root, 'multi-partial.ts');
  await fs.promises.writeFile(
    multiPartialPath,
    ['// line 0', '// line 1', '// line 2', '// line 3', '// line 4', '// line 5', ''].join('\n'),
    'utf8',
  );
  const multiPartialDoc = await vscode.workspace.openTextDocument(multiPartialPath);
  const multiPartialEditor = await vscode.window.showTextDocument(multiPartialDoc);
  selectLines(multiPartialEditor, 1, 4);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  await waitFor(
    async () => {
      const marks = (await readMarksFiles())['multi-partial.ts']?.marks ?? [];
      return marks.length === 1 && marks[0].startLine === 1 && marks[0].endLine === 4;
    },
    'multi partial baseline mark saved',
  );
  await multiPartialEditor.edit((builder) =>
    builder.replace(multiPartialDoc.lineAt(0).range, '// local line 0'),
  );
  await waitFor(() => multiPartialDoc.isDirty, 'multi partial document is dirty');
  await sleep(300);

  const filesBeforePartialClear = await readMarksFiles();
  await writeMarksFile({
    ...filesBeforePartialClear,
    'multi-partial.ts': {
      marks: [
        {
          id: 'other-ide-left',
          startLine: 1,
          endLine: 1,
          state: 'reviewed',
          textHash: computeLineHash('// line 1'),
          markedAt: new Date().toISOString(),
        },
      ],
    },
  });
  await sleep(700);
  await multiPartialDoc.save();
  const marksAfterPartialClear = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['multi-partial.ts']?.marks ?? [];
      return marks.length === 1 && marks[0].startLine === 1 && marks[0].endLine === 1
        ? marks
        : undefined;
    },
    'partial clear from other IDE survives local save',
    5000,
  );
  assert.equal(marksAfterPartialClear[0].id, 'other-ide-left');
  assert.equal(marksAfterPartialClear[0].textHash, computeLineHash('// line 1'));
  assert.equal(
    marksAfterPartialClear.some((mark) => mark.startLine <= 2 && mark.endLine >= 2),
    false,
  );

  const filesBeforeStateBaseline = await readMarksFiles();
  await writeMarksFile({
    ...filesBeforeStateBaseline,
    'multi-partial.ts': {
      marks: [
        {
          id: 'b-base',
          startLine: 1,
          endLine: 4,
          state: 'reviewed',
          textHash: computeLineHash('// line 1\n// line 2\n// line 3\n// line 4'),
          markedAt: new Date().toISOString(),
        },
      ],
    },
  });
  await sleep(700);
  await multiPartialEditor.edit((builder) =>
    builder.replace(multiPartialDoc.lineAt(0).range, '// local line 0b'),
  );
  await waitFor(() => multiPartialDoc.isDirty, 'multi partial document dirty for state change');
  await sleep(300);
  const filesBeforeStateChange = await readMarksFiles();
  await writeMarksFile({
    ...filesBeforeStateChange,
    'multi-partial.ts': {
      marks: [
        {
          id: 'other-ide-left-12',
          startLine: 1,
          endLine: 2,
          state: 'reviewed',
          textHash: computeLineHash('// line 1\n// line 2'),
          markedAt: new Date().toISOString(),
        },
        {
          id: 'other-ide-question-3',
          startLine: 3,
          endLine: 3,
          state: 'question',
          textHash: computeLineHash('// line 3'),
          markedAt: new Date().toISOString(),
        },
        {
          id: 'other-ide-right-44',
          startLine: 4,
          endLine: 4,
          state: 'reviewed',
          textHash: computeLineHash('// line 4'),
          markedAt: new Date().toISOString(),
        },
      ],
    },
  });
  await sleep(700);
  await multiPartialDoc.save();
  const marksAfterStateChange = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['multi-partial.ts']?.marks ?? [];
      return marks.length === 3 ? marks : undefined;
    },
    'partial state change from other IDE survives local save',
    5000,
  );
  assert.deepEqual(
    marksAfterStateChange.map((mark) => [mark.id, mark.startLine, mark.endLine, mark.state]),
    [
      ['other-ide-left-12', 1, 2, 'reviewed'],
      ['other-ide-question-3', 3, 3, 'question'],
      ['other-ide-right-44', 4, 4, 'reviewed'],
    ],
  );
  assert.equal(marksAfterStateChange[0].textHash, computeLineHash('// line 1\n// line 2'));
  assert.equal(marksAfterStateChange[1].textHash, computeLineHash('// line 3'));
  assert.equal(marksAfterStateChange[2].textHash, computeLineHash('// line 4'));
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  await fs.promises.rm(multiPartialPath, { force: true });
  {
    const files = await readMarksFiles();
    delete files['multi-partial.ts'];
    await writeMarksFile(files);
  }
  await sleep(300);

  // 24. Discarding a conflicting save destroys the draft immediately and a
  //     later unrelated save does not write abandoned marks.
  const conflictDiscardPath = path.join(root, 'conflict-discard.ts');
  await fs.promises.writeFile(
    conflictDiscardPath,
    ['l0', 'l1', 'l2', 'l3', 'l4', 'l5', ''].join('\n'),
    'utf8',
  );
  const conflictDiscardDoc = await vscode.workspace.openTextDocument(conflictDiscardPath);
  const conflictDiscardEditor = await vscode.window.showTextDocument(conflictDiscardDoc);
  selectLines(conflictDiscardEditor, 2, 2);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  const conflictBaseline = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['conflict-discard.ts']?.marks ?? [];
      return marks.length === 1 && marks[0].startLine === 2 && marks[0].endLine === 2
        ? marks
        : undefined;
    },
    'conflict discard baseline mark saved',
  );
  const conflictBaselineId = conflictBaseline[0].id;
  const conflictBaselineHash = conflictBaseline[0].textHash;
  const rawBeforeConflict = await readMarksRaw();

  await conflictDiscardEditor.edit((builder) =>
    builder.replace(conflictDiscardDoc.lineAt(4).range, 'l4 local dirty'),
  );
  await waitFor(() => conflictDiscardDoc.isDirty, 'conflict discard document is dirty');
  selectLines(conflictDiscardEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeConflict);

  await sleep(300);
  const diskBeforeConflict = await fs.promises.readFile(conflictDiscardPath, 'utf8');
  await fs.promises.writeFile(
    conflictDiscardPath,
    diskBeforeConflict.replace('l5', 'l5 external'),
    'utf8',
  );
  await sleep(500);
  const conflictSaveResult = await conflictDiscardDoc.save();
  assert.equal(conflictSaveResult, false, 'conflicting save returns false');
  assert.equal(conflictDiscardDoc.isDirty, true);
  assert.equal(await readMarksRaw(), rawBeforeConflict);

  const revertEvents = [];
  const revertChangeDisposable = vscode.workspace.onDidChangeTextDocument((event) => {
    if (event.document === conflictDiscardDoc) {
      revertEvents.push({
        kind: 'change',
        contentChanges: event.contentChanges.length,
        isDirty: conflictDiscardDoc.isDirty,
      });
    }
  });
  const revertSaveDisposable = vscode.workspace.onDidSaveTextDocument((savedDoc) => {
    if (savedDoc === conflictDiscardDoc) {
      revertEvents.push({
        kind: 'didSave',
        contentChanges: 0,
        isDirty: conflictDiscardDoc.isDirty,
      });
    }
  });
  const revertStartedAt = Date.now();
  try {
    await vscode.commands.executeCommand('workbench.action.files.revert');
    await waitFor(
      () => !conflictDiscardDoc.isDirty,
      'revert returns conflict document to clean state',
      2000,
    );
  } finally {
    revertChangeDisposable.dispose();
    revertSaveDisposable.dispose();
  }
  assert.ok(
    revertEvents.some(
      (event) => event.kind === 'change' && event.contentChanges > 0 && event.isDirty === false,
    ),
    'revert emits a content change event while the document is clean',
  );
  assert.equal(
    revertEvents.some((event) => event.kind === 'didSave'),
    false,
    'revert does not emit a save event',
  );

  selectLines(conflictDiscardEditor, 1, 1);
  await conflictDiscardEditor.edit((builder) =>
    builder.replace(conflictDiscardDoc.lineAt(1).range, 'l1 unrelated'),
  );
  await conflictDiscardDoc.save();
  const unrelatedSaveElapsed = Date.now() - revertStartedAt;
  assert.ok(
    unrelatedSaveElapsed < 1500,
    `unrelated save after revert should complete before the 5s TTL (took ${unrelatedSaveElapsed}ms)`,
  );
  const marksAfterDiscardSave = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['conflict-discard.ts']?.marks ?? [];
      return marks.length === 1 &&
        marks[0].id === conflictBaselineId &&
        marks[0].startLine === 2 &&
        marks[0].endLine === 2 &&
        marks[0].textHash === conflictBaselineHash
        ? marks
        : undefined;
    },
    'only baseline mark remains after revert and unrelated save',
    5000,
  );
  assert.equal(
    marksAfterDiscardSave.some((mark) => mark.state === 'question'),
    false,
  );
  await sleep(5200);
  const marksAfterTtlWindow = (await readMarksFiles())['conflict-discard.ts']?.marks ?? [];
  assert.deepEqual(
    marksAfterTtlWindow.map((mark) => [mark.id, mark.startLine, mark.endLine, mark.state]),
    [[conflictBaselineId, 2, 2, 'reviewed']],
  );
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  await fs.promises.rm(conflictDiscardPath, { force: true });
  {
    const files = await readMarksFiles();
    delete files['conflict-discard.ts'];
    await writeMarksFile(files);
  }
  await sleep(300);

  // 25. A transient marks.json commit failure is retried automatically.
  const commitRetryPath = path.join(root, 'commit-retry.ts');
  await fs.promises.writeFile(commitRetryPath, ['a', 'b', 'c', ''].join('\n'), 'utf8');
  const commitRetryDoc = await vscode.workspace.openTextDocument(commitRetryPath);
  const commitRetryEditor = await vscode.window.showTextDocument(commitRetryDoc);
  selectLines(commitRetryEditor, 1, 1);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  const commitRetryBaseline = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['commit-retry.ts']?.marks ?? [];
      return marks.length === 1 && marks[0].startLine === 1 && marks[0].endLine === 1
        ? marks
        : undefined;
    },
    'commit retry baseline mark saved',
  );
  const commitRetryBaselineId = commitRetryBaseline[0].id;
  const commitRetryBaselineHash = commitRetryBaseline[0].textHash;
  const rawBeforeCommitRetry = await readMarksRaw();

  await commitRetryEditor.edit((builder) =>
    builder.insert(new vscode.Position(0, 0), '// top\n'),
  );
  await waitFor(() => commitRetryDoc.isDirty, 'commit retry document is dirty');
  selectLines(commitRetryEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeCommitRetry);

  await fs.promises.writeFile(marksPath, '{"version": 1, "files":', 'utf8');
  await sleep(500);
  const commitRetrySaveResult = await commitRetryDoc.save();
  assert.equal(commitRetrySaveResult, true, 'source file save succeeds');
  await waitFor(() => !commitRetryDoc.isDirty, 'commit retry document clean after save', 2000);
  assert.equal(await readMarksRaw(), '{"version": 1, "files":');

  await fs.promises.writeFile(marksPath, rawBeforeCommitRetry, 'utf8');
  const marksAfterAutoRetry = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['commit-retry.ts']?.marks ?? [];
      if (marks.length !== 2) {
        return undefined;
      }
      const reviewed = marks.find((mark) => mark.state === 'reviewed');
      const question = marks.find((mark) => mark.state === 'question');
      if (
        reviewed?.id !== commitRetryBaselineId ||
        reviewed.startLine !== 2 ||
        reviewed.endLine !== 2 ||
        reviewed.textHash !== commitRetryBaselineHash ||
        question?.startLine !== 0 ||
        question.endLine !== 0 ||
        question.textHash !== computeLineHash('// top')
      ) {
        return undefined;
      }
      return marks;
    },
    'failed commit retried automatically after marks.json recovery',
    6000,
  );
  assert.equal(marksAfterAutoRetry.length, 2);
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  await fs.promises.rm(commitRetryPath, { force: true });
  {
    const files = await readMarksFiles();
    delete files['commit-retry.ts'];
    await writeMarksFile(files);
  }
  await sleep(300);

  // 25b. A valid old marks.json whose commit write fails must not be pruned
  //      before the automatic retry commits the saved draft.
  const commitRetryValidPath = path.join(root, 'commit-retry-valid.ts');
  await fs.promises.writeFile(commitRetryValidPath, ['a', 'b', 'c', ''].join('\n'), 'utf8');
  const commitRetryValidDoc = await vscode.workspace.openTextDocument(commitRetryValidPath);
  const commitRetryValidEditor = await vscode.window.showTextDocument(commitRetryValidDoc);
  selectLines(commitRetryValidEditor, 1, 1);
  await vscode.commands.executeCommand('reviewMarker.markReviewed');
  const commitRetryValidBaseline = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['commit-retry-valid.ts']?.marks ?? [];
      return marks.length === 1 && marks[0].startLine === 1 && marks[0].endLine === 1
        ? marks
        : undefined;
    },
    'commit retry valid baseline mark saved',
  );
  const commitRetryValidBaselineId = commitRetryValidBaseline[0].id;
  const commitRetryValidBaselineHash = commitRetryValidBaseline[0].textHash;
  const rawBeforeCommitRetryValid = await readMarksRaw();

  await commitRetryValidEditor.edit((builder) =>
    builder.insert(new vscode.Position(0, 0), '// top\n'),
  );
  await waitFor(() => commitRetryValidDoc.isDirty, 'commit retry valid document is dirty');
  selectLines(commitRetryValidEditor, 0, 0);
  await vscode.commands.executeCommand('reviewMarker.markQuestion');
  await sleep(300);
  assert.equal(await readMarksRaw(), rawBeforeCommitRetryValid);

  const tempPathFor = (index) => `${marksPath}.${process.pid}-${index}.tmp`;
  try {
    for (let index = 0; index < 500; index += 1) {
      const tempPath = tempPathFor(index);
      await fs.promises.mkdir(tempPath, { recursive: true });
      await fs.promises.writeFile(path.join(tempPath, 'sentinel'), '1', 'utf8');
    }
    const saved = await commitRetryValidDoc.save();
    assert.equal(saved, true, 'source file save succeeds in 25b');
    await waitFor(() => !commitRetryValidDoc.isDirty, 'commit retry valid document clean', 2000);
    await sleep(150);
    assert.equal(
      await readMarksRaw(),
      rawBeforeCommitRetryValid,
      'valid old marks.json stays intact after failed commit and clean validation',
    );
  } finally {
    for (let index = 0; index < 500; index += 1) {
      try {
        fs.rmSync(tempPathFor(index), { recursive: true, force: true });
      } catch {
        // ignore cleanup errors
      }
    }
  }
  await sleep(300);
  const marksBeforeRetry = (await readMarksFiles())['commit-retry-valid.ts']?.marks ?? [];
  assert.ok(
    marksBeforeRetry.some((mark) => mark.id === commitRetryValidBaselineId),
    'baseline mark id is not pruned while the commit retry is pending',
  );
  const marksAfterValidRetry = await waitFor(
    async () => {
      const marks = (await readMarksFiles())['commit-retry-valid.ts']?.marks ?? [];
      if (marks.length !== 2) {
        return undefined;
      }
      const reviewed = marks.find((mark) => mark.state === 'reviewed');
      const question = marks.find((mark) => mark.state === 'question');
      if (
        reviewed?.id !== commitRetryValidBaselineId ||
        reviewed.startLine !== 2 ||
        reviewed.endLine !== 2 ||
        reviewed.textHash !== commitRetryValidBaselineHash ||
        question?.startLine !== 0 ||
        question.endLine !== 0 ||
        question.textHash !== computeLineHash('// top')
      ) {
        return undefined;
      }
      return marks;
    },
    'failed valid commit retried automatically after write recovery',
    6000,
  );
  assert.equal(marksAfterValidRetry.length, 2);
  await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
  await fs.promises.rm(commitRetryValidPath, { force: true });
  {
    const files = await readMarksFiles();
    delete files['commit-retry-valid.ts'];
    await writeMarksFile(files);
  }
  await sleep(300);

  assert.ok(reopenedEditor);
  assert.ok(reopenedAgainEditor);
}

module.exports = {
  async run() {
    const resultPath = process.env.HRM_TEST_RESULT;
    try {
      await runTests();
      if (resultPath) {
        fs.writeFileSync(resultPath, JSON.stringify({ ok: true }), 'utf8');
      }
    } catch (error) {
      if (resultPath) {
        fs.writeFileSync(
          resultPath,
          JSON.stringify({ ok: false, error: error && error.stack ? error.stack : String(error) }),
          'utf8',
        );
      }
      throw error;
    }
  },
};
