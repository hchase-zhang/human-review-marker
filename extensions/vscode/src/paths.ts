import * as path from 'node:path';
import type * as vscode from 'vscode';

/**
 * Returns a workspace-folder-relative POSIX path for a local file URI, or
 * undefined when the URI is outside the folder / not on the local file scheme.
 */
export function workspaceRelativePath(folder: vscode.WorkspaceFolder, uri: vscode.Uri): string | undefined {
  if (uri.scheme !== 'file' || folder.uri.scheme !== 'file') {
    return undefined;
  }
  const relative = path.relative(folder.uri.fsPath, uri.fsPath);
  if (!relative || relative === '..' || relative.startsWith(`..${path.sep}`) || path.isAbsolute(relative)) {
    return undefined;
  }
  return relative.split(path.sep).join('/');
}

export function isFileNotFound(error: unknown): boolean {
  return (
    typeof error === 'object' &&
    error !== null &&
    'code' in error &&
    (error as { code?: unknown }).code === 'FileNotFound'
  );
}
