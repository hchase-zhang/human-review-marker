import { readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { hashMarkedLines } from '../src/core/hash';
import {
  normalizeTextForComparison,
  splitSourceTextLines,
  resolveDocumentState,
  computeLineChanges,
} from '../src/core/document-state';
import { applyTextChangesToMarks } from '../src/core/changes';
import type { TextChange } from '../src/core/changes';
import {
  validateMarksAgainstLines,
  normalizeMarks,
  applyMarkState,
  clearMarksInRange,
} from '../src/core/marks';
import {
  createMarkDraft,
  applyDraftChanges,
  markRangeInDraft,
  clearRangeInDraft,
  clearAllInDraft,
} from '../src/core/draft';
import type { MarkDraft } from '../src/core/draft';
import { mergeMarksOnSave } from '../src/core/save-merge';
import { parseMarksFile, serializeMarksFile } from '../src/core/schema';
import { selectionToLineRange } from '../src/core/selection';
import type { SelectionLike } from '../src/core/selection';
import {
  isMarksStoragePath,
  isPathAtOrUnder,
  mapRelativePathUnderRename,
  shouldPruneStaleMarks,
} from '../src/core/source-cleanup';
import type { StaleMarkCleanupInput } from '../src/core/source-cleanup';
import type { Mark, MarkState, MarksFile } from '../src/core/types';

interface DraftVector {
  marks: Mark[];
  baseIds: string[];
  localIds: string[];
}

interface VectorCase {
  name: string;
  operation: string;
  input: unknown;
  expected: Record<string, unknown>;
}

interface VectorFile {
  version: number;
  cases: VectorCase[];
}

interface MarksInput {
  lines: string[];
  marks: Mark[];
}

interface NewIdsInput {
  newIds: string[];
}

const vectorsDirectory = path.resolve(
  path.dirname(fileURLToPath(import.meta.url)),
  '../../../spec/vectors',
);

function draftFromJson(draft: DraftVector): MarkDraft {
  return {
    marks: draft.marks,
    baseIds: new Set(draft.baseIds),
    localIds: new Set(draft.localIds),
  };
}

function draftToJson(draft: MarkDraft): DraftVector {
  return {
    marks: [...draft.marks],
    baseIds: [...draft.baseIds].sort(),
    localIds: [...draft.localIds].sort(),
  };
}

function withNewIds(ids: string[], action: (newId: () => string) => unknown): unknown {
  let index = 0;
  const newId = () => {
    if (index >= ids.length) {
      throw new Error('Vector ran out of newIds.');
    }
    return ids[index++];
  };
  const result = action(newId);
  if (index !== ids.length) {
    throw new Error(`Vector consumed ${index} of ${ids.length} newIds.`);
  }
  return result;
}

function actualForCase(vectorCase: VectorCase): unknown {
  const input = vectorCase.input;

  switch (vectorCase.operation) {
    case 'hash-marked-lines': {
      const typedInput = input as { lines: string[]; startLine: number; endLine: number };
      return {
        textHash: hashMarkedLines(typedInput.lines, typedInput.startLine, typedInput.endLine),
      };
    }
    case 'normalize-text-for-comparison': {
      const typedInput = input as { text: string };
      return { text: normalizeTextForComparison(typedInput.text) };
    }
    case 'split-source-text-lines': {
      const typedInput = input as { sourceText: string };
      return { lines: splitSourceTextLines(typedInput.sourceText) };
    }
    case 'resolve-document-state': {
      const typedInput = input as { isDirty: boolean; bufferText: string; sourceText: string };
      return {
        state: resolveDocumentState(
          typedInput.isDirty,
          typedInput.bufferText,
          typedInput.sourceText,
        ),
      };
    }
    case 'compute-line-changes': {
      const typedInput = input as { beforeLines: string[]; afterLines: string[] };
      return { changes: computeLineChanges(typedInput.beforeLines, typedInput.afterLines) };
    }
    case 'apply-text-changes-to-marks': {
      const typedInput = input as {
        marks: Mark[];
        changes: TextChange[];
        linesAfter: string[];
      };
      return {
        marks: applyTextChangesToMarks(typedInput.marks, typedInput.changes, typedInput.linesAfter),
      };
    }
    case 'validate-marks-against-lines': {
      const typedInput = input as MarksInput;
      return { marks: validateMarksAgainstLines(typedInput.marks, typedInput.lines) };
    }
    case 'normalize-marks': {
      const typedInput = input as MarksInput;
      return { marks: normalizeMarks(typedInput.marks, typedInput.lines) };
    }
    case 'apply-mark-state': {
      const typedInput = input as MarksInput &
        NewIdsInput & {
          startLine: number;
          endLine: number;
          state: MarkState;
          now: string;
        };
      return {
        marks: withNewIds(typedInput.newIds, (newId) =>
          applyMarkState(
            typedInput.marks,
            typedInput.lines,
            typedInput.startLine,
            typedInput.endLine,
            typedInput.state,
            { now: typedInput.now, newId },
          ),
        ),
      };
    }
    case 'clear-marks-in-range': {
      const typedInput = input as MarksInput &
        NewIdsInput & { startLine: number; endLine: number };
      return {
        marks: withNewIds(typedInput.newIds, (newId) =>
          clearMarksInRange(
            typedInput.marks,
            typedInput.lines,
            typedInput.startLine,
            typedInput.endLine,
            newId,
          ),
        ),
      };
    }
    case 'create-mark-draft': {
      const typedInput = input as { baselineMarks: Mark[] };
      return { draft: draftToJson(createMarkDraft(typedInput.baselineMarks)) };
    }
    case 'apply-draft-changes': {
      const typedInput = input as {
        draft: DraftVector;
        changes: TextChange[];
        linesAfter: string[];
      };
      return {
        draft: draftToJson(
          applyDraftChanges(
            draftFromJson(typedInput.draft),
            typedInput.changes,
            typedInput.linesAfter,
          ),
        ),
      };
    }
    case 'mark-range-in-draft': {
      const typedInput = input as MarksInput &
        NewIdsInput & {
          draft: DraftVector;
          startLine: number;
          endLine: number;
          state: MarkState;
          now: string;
        };
      return {
        draft: draftToJson(
          withNewIds(typedInput.newIds, (newId) =>
            markRangeInDraft(
              draftFromJson(typedInput.draft),
              typedInput.lines,
              typedInput.startLine,
              typedInput.endLine,
              typedInput.state,
              { now: typedInput.now, newId },
            ),
          ) as MarkDraft,
        ),
      };
    }
    case 'clear-range-in-draft': {
      const typedInput = input as MarksInput &
        NewIdsInput & {
          draft: DraftVector;
          startLine: number;
          endLine: number;
        };
      return {
        draft: draftToJson(
          withNewIds(typedInput.newIds, (newId) =>
            clearRangeInDraft(
              draftFromJson(typedInput.draft),
              typedInput.lines,
              typedInput.startLine,
              typedInput.endLine,
              newId,
            ),
          ) as MarkDraft,
        ),
      };
    }
    case 'clear-all-in-draft': {
      const typedInput = input as { draft: DraftVector };
      return { draft: draftToJson(clearAllInDraft(draftFromJson(typedInput.draft))) };
    }
    case 'merge-marks-on-save': {
      const typedInput = input as {
        latestMarks: Mark[];
        draft: DraftVector;
        savedLines: string[];
      };
      return {
        marks: mergeMarksOnSave(
          typedInput.latestMarks,
          draftFromJson(typedInput.draft),
          typedInput.savedLines,
        ),
      };
    }
    case 'parse-marks-file': {
      const typedInput = input as { raw: string };
      try {
        return { ok: true, file: parseMarksFile(typedInput.raw) };
      } catch {
        return { ok: false };
      }
    }
    case 'serialize-marks-file': {
      const typedInput = input as { file: MarksFile };
      return { content: serializeMarksFile(typedInput.file) };
    }
    case 'selection-to-line-range': {
      const typedInput = input as SelectionLike;
      return {
        range: selectionToLineRange({
          start: typedInput.start,
          end: typedInput.end,
        }) ?? null,
      };
    }
    case 'is-marks-storage-path': {
      const typedInput = input as { relativePath: string };
      return { result: isMarksStoragePath(typedInput.relativePath) };
    }
    case 'is-path-at-or-under': {
      const typedInput = input as { filePath: string; basePath: string };
      return { result: isPathAtOrUnder(typedInput.filePath, typedInput.basePath) };
    }
    case 'map-relative-path-under-rename': {
      const typedInput = input as {
        relativePath: string;
        oldRelativePath: string;
        newRelativePath: string;
      };
      return {
        result:
          mapRelativePathUnderRename(
            typedInput.relativePath,
            typedInput.oldRelativePath,
            typedInput.newRelativePath,
          ) ?? null,
      };
    }
    case 'should-prune-stale-marks': {
      const typedInput = input as StaleMarkCleanupInput;
      return {
        result: shouldPruneStaleMarks({
          relativePath: typedInput.relativePath,
          hasMarks: typedInput.hasMarks,
          document: typedInput.document,
        }),
      };
    }
    default:
      throw new Error(`Unknown vector operation: ${vectorCase.operation}`);
  }
}

const vectorFileNames = readdirSync(vectorsDirectory)
  .filter((fileName) => fileName.endsWith('.json'))
  .sort();

for (const fileName of vectorFileNames) {
  const vectorFile = JSON.parse(
    readFileSync(path.join(vectorsDirectory, fileName), 'utf8'),
  ) as VectorFile;

  describe(`spec vectors: ${fileName}`, () => {
    it('uses vector format version 1', () => {
      expect(vectorFile.version).toBe(1);
    });

    for (const vectorCase of vectorFile.cases) {
      it(vectorCase.name, () => {
        expect(actualForCase(vectorCase)).toEqual(vectorCase.expected);
      });
    }
  });
}
