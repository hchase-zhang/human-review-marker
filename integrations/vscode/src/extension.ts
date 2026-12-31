import * as vscode from 'vscode';
import { ReviewMarkerController } from './controller';
import { MarkStore } from './store';

let activeStore: MarkStore | undefined;

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  const output = vscode.window.createOutputChannel('Human Review Marker');
  const store = new MarkStore(output);
  activeStore = store;

  await store.loadInitialFolders();

  const controller = new ReviewMarkerController({
    extensionUri: context.extensionUri,
    store,
    output,
  });

  context.subscriptions.push(
    output,
    store,
    controller,
    vscode.commands.registerCommand('reviewMarker.markReviewed', () =>
      controller.markState('reviewed'),
    ),
    vscode.commands.registerCommand('reviewMarker.markQuestion', () =>
      controller.markState('question'),
    ),
    vscode.commands.registerCommand('reviewMarker.clearSelectionMarks', () =>
      controller.clearSelectionMarks(),
    ),
    vscode.commands.registerCommand('reviewMarker.clearFileMarks', () =>
      controller.clearFileMarks(),
    ),
  );

  await controller.initialize();
}

export async function deactivate(): Promise<void> {
  if (activeStore) {
    const store = activeStore;
    activeStore = undefined;
    await store.flushAll();
  }
}
