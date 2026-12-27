import { spawn, spawnSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const extensionDir = path.resolve(here, '..', '..');

function findVsCodeExecutable() {
  const candidates = [
    process.env.VSCODE_EXE,
    process.env.LOCALAPPDATA ? path.join(process.env.LOCALAPPDATA, 'Programs', 'Microsoft VS Code', 'Code.exe') : undefined,
    process.env.LOCALAPPDATA ? path.join(process.env.LOCALAPPDATA, 'Programs', 'Microsoft VS Code Insiders', 'Code - Insiders.exe') : undefined,
    '/usr/share/code/code',
    '/Applications/Visual Studio Code.app/Contents/MacOS/Electron',
  ].filter(Boolean);
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return undefined;
}

const executable = findVsCodeExecutable();
if (!executable) {
  console.error('Could not find VS Code. Set VSCODE_EXE to the VS Code executable path.');
  process.exit(2);
}

const tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hrm-it-'));
const workspaceDir = path.join(tempRoot, 'workspace');
const userDataDir = path.join(tempRoot, 'user-data');
const extensionsDir = path.join(tempRoot, 'extensions');
const resultPath = path.join(tempRoot, 'result.json');
fs.mkdirSync(workspaceDir, { recursive: true });
fs.writeFileSync(
  path.join(workspaceDir, 'sample.ts'),
  ['const zero = 0;', 'const one = 1;', 'const two = 2;', 'const three = 3;', 'const four = 4;', ''].join('\n'),
  'utf8',
);
fs.mkdirSync(path.join(workspaceDir, '.human-review-marker'), { recursive: true });
fs.writeFileSync(
  path.join(workspaceDir, '.human-review-marker', 'marks.json'),
  `${JSON.stringify(
    {
      version: 1,
      files: {
        'startup-missing/orphan.ts': {
          marks: [
            {
              id: 'startup-orphan',
              startLine: 0,
              endLine: 0,
              state: 'reviewed',
              textHash: `sha256:${crypto.createHash('sha256').update('const missing = 0;', 'utf8').digest('hex')}`,
              markedAt: new Date().toISOString(),
            },
          ],
        },
      },
    },
    null,
    2,
  )}\n`,
  'utf8',
);

const args = [
  `--user-data-dir=${userDataDir}`,
  `--extensions-dir=${extensionsDir}`,
  '--disable-gpu',
  '--disable-workspace-trust',
  '--skip-welcome',
  '--skip-release-notes',
  '--new-window',
  '--wait',
  `--extensionDevelopmentPath=${extensionDir}`,
  `--extensionTestsPath=${path.join(here, 'index.js')}`,
  workspaceDir,
];

const env = { ...process.env, HRM_TEST_RESULT: resultPath };
delete env.ELECTRON_RUN_AS_NODE;

console.log(`Launching ${executable} with an isolated profile...`);
const child = spawn(executable, args, { env, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: false });
let stdout = '';
let stderr = '';
child.stdout.on('data', (chunk) => {
  stdout += chunk.toString();
});
child.stderr.on('data', (chunk) => {
  stderr += chunk.toString();
});

let timedOut = false;
const timeout = setTimeout(() => {
  timedOut = true;
  if (process.platform === 'win32') {
    spawnSync('taskkill', ['/pid', String(child.pid), '/T', '/F'], { stdio: 'ignore' });
  } else {
    child.kill('SIGKILL');
  }
}, 120000);

const exitCode = await new Promise((resolve) => {
  child.on('error', (error) => {
    console.error('Failed to launch VS Code:', error.message);
    resolve(1);
  });
  child.on('close', (code) => resolve(code ?? 1));
});
clearTimeout(timeout);

let result;
if (fs.existsSync(resultPath)) {
  try {
    result = JSON.parse(fs.readFileSync(resultPath, 'utf8'));
  } catch (error) {
    result = { ok: false, error: `Could not parse result: ${error.message}` };
  }
}

if (result?.ok) {
  console.log('Integration tests passed.');
} else {
  console.error('Integration tests failed.');
  if (timedOut) {
    console.error('Timed out waiting for VS Code to exit.');
  }
  if (result?.error) {
    console.error(result.error);
  }
  if (stdout.trim()) {
    console.error('--- stdout ---\n' + stdout.trim());
  }
  if (stderr.trim()) {
    console.error('--- stderr ---\n' + stderr.trim());
  }
  console.error(`Temp files kept at: ${tempRoot}`);
}

try {
  if (result?.ok) {
    fs.rmSync(tempRoot, { recursive: true, force: true });
  }
} catch {
  // ignore cleanup errors
}

process.exit(result?.ok ? 0 : 1);
