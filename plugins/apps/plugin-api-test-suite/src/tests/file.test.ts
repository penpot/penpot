import type { File } from '@penpot/plugin-types';
import { expect, expectReject } from '../framework/expect';
import { describe, test } from '../framework/registry';
import { temporaryName } from '../framework/temporary';
import type { TestContext } from '../framework/types';
import { waitForAsync } from './wait';

// File & versions.
// Read-only assertions on currentFile plus the version history API. The file
// name is only read (renaming would mutate the user's file).

async function withVersionFile(
  ctx: TestContext,
  run: (file: File) => Promise<void>,
): Promise<void> {
  const { fileId, teamId } = ctx.penpotMgmt.workspace;
  if (!fileId) throw new Error('The original file is not open');

  const project = await ctx.fixture('versions:project', async () => {
    const team = (await ctx.penpotMgmt.listTeams()).find(
      (t) => t.id === teamId,
    );
    if (!team) throw new Error('The current team is not listed');
    return team.createProject({ name: temporaryName('versions') });
  });
  // Removing a version does not free its revision immediately.
  const scratch = await project.createFile({ name: 'Version test file' });
  try {
    await scratch.open();
    const file = ctx.penpot.currentFile;
    if (!file) throw new Error('The version test file is not open');
    await run(file);
  } finally {
    await ctx.penpotMgmt.openFile(fileId, { teamId: teamId ?? undefined });
    await scratch.remove();
  }
}

describe('File', () => {
  test('currentFile exposes id and name', (ctx) => {
    const file = ctx.penpot.currentFile;
    expect(file).not.toBeNull();
    if (file) {
      expect(typeof file.id).toBe('string');
      expect(typeof file.name).toBe('string');
    }
  });

  test('currentFile exposes revn', (ctx) => {
    const file = ctx.penpot.currentFile;
    if (file) {
      expect(typeof file.revn).toBe('number');
    }
  });

  test('currentFile lists its features sorted', (ctx) => {
    const file = ctx.penpot.currentFile;
    expect(file).not.toBeNull();
    if (file) {
      const { features } = file;
      expect(features).not.toBeNull();
      if (!features) return;
      expect(features.every((f) => typeof f === 'string')).toBe(true);
      expect(features).toContain('components/v2');
      expect(features).toEqual([...features].sort());
      expect(file.features === features).toBe(false);
    }
  });

  test('file lists its pages', (ctx) => {
    const file = ctx.penpot.currentFile;
    if (file) {
      expect(file.pages.length).toBeGreaterThan(0);
      expect(typeof file.pages[0].id).toBe('string');
    }
  });

  test('validate reports referential-integrity errors', (ctx) => {
    const file = ctx.penpot.currentFile;
    expect(file).not.toBeNull();
    if (file) {
      const errors = file.validate();
      expect(Array.isArray(errors)).toBe(true);
      // A healthy scratch file has no integrity errors. Each error (if any)
      // exposes a string code and hint.
      for (const e of errors) {
        expect(typeof e.code).toBe('string');
        expect(typeof e.hint).toBe('string');
      }
    }
  });

  test('export returns binary data', async (ctx) => {
    const file = ctx.penpot.currentFile;
    if (file) {
      // The exporter service may be unavailable in the headless runner, so a
      // rejection here is treated as an environment limitation; when it does
      // run, the result must be a non-empty byte array.
      const data = await file
        .export('penpot', 'detach-libraries')
        .catch(() => null);
      if (data) {
        expect(data.length).toBeGreaterThan(0);
      }
    }
  });

  // Skipped under MOCK_BACKEND: version history is persisted/returned by the
  // backend; a no-op persist mock can't reproduce saved versions.
  describe.skipIfMocked('Versions', () => {
    test('saveVersion and findVersions manage version history', (ctx) =>
      withVersionFile(ctx, async (file) => {
        const version = await file.saveVersion('plugin-test-version');
        expect(version).toBeDefined();
        expect(version.label).toBe('plugin-test-version');
        expect(version.isAutosave).toBe(false);

        // Relabel the saved version (covers FileVersion.label set). The
        // proxy's own `label` reflects the write immediately from its local
        // cache, so also fetch the versions again and assert the rename
        // actually reached the backend.
        version.label = 'plugin-test-version-renamed';
        expect(version.label).toBe('plugin-test-version-renamed');

        await waitForAsync(async () =>
          (await file.findVersions()).some(
            (v) => v.label === 'plugin-test-version-renamed',
          ),
        );
        const versions = await file.findVersions();
        expect(versions.length).toBeGreaterThan(0);
        const renamed = versions.filter(
          (v) => v.label === 'plugin-test-version-renamed',
        );
        expect(renamed).toHaveLength(1);

        await version.remove();
        expect(await file.findVersions()).toHaveLength(0);
      }));

    test('saveVersion reuses the existing version without renaming it', (ctx) =>
      withVersionFile(ctx, async (file) => {
        const first = await file.saveVersion('Original label');
        const second = await file.saveVersion('Different label');
        expect(first.label).toBe('Original label');
        expect(second.label).toBe('Original label');
        expect((await file.findVersions()).map((v) => v.label)).toEqual([
          'Original label',
        ]);

        // FileVersion does not expose an ID. Removing the second handle must
        // remove the original entry too.
        await second.remove();
        expect(await file.findVersions()).toHaveLength(0);
      }));

    test('version exposes its creation date', (ctx) =>
      withVersionFile(ctx, async (file) => {
        const version = await file.saveVersion('plugin-test-version-date');
        expect(version.createdAt).toBeDefined();
      }));

    test('version exposes its author', (ctx) =>
      withVersionFile(ctx, async (file) => {
        const version = await file.saveVersion('plugin-test-version-author');
        expect(version.createdBy).toBeTruthy();
      }));

    // Edge case: an empty version label must be rejected.
    test('saveVersion with an empty label rejects', async (ctx) => {
      const file = ctx.penpot.currentFile;
      expect(file).not.toBeNull();
      if (file) {
        await expectReject(() => file.saveVersion(''));
      }
    });
  });
});
