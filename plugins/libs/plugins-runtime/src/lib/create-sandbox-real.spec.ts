import { describe, it, vi, expect, beforeAll } from 'vitest';
import 'ses';
import { createSandbox } from './create-sandbox.js';
import type { createPluginManager } from './plugin-manager';

vi.mock('./api', () => ({
  createApi: vi.fn().mockReturnValue({
    penpot: { closePlugin: vi.fn() },
    penpotMgmt: {},
  }),
}));

// Uses the real SES compartment. Vitest isolates each spec file in its own
// worker, so the intrinsics hardened here do not leak into other specs.

function makeSandbox(code: string) {
  const plugin = {
    manifest: { scope: 'workspace' },
    code,
    timeouts: new Set(),
    intervals: new Set(),
  } as unknown as Awaited<ReturnType<typeof createPluginManager>>;

  const sandbox = createSandbox(plugin);
  sandbox.evaluate();
  return sandbox;
}

function globalKeys(sandbox: ReturnType<typeof createSandbox>) {
  return Object.getOwnPropertyNames(sandbox.compartment.globalThis);
}

describe('createSandbox cleanGlobalThis with a real SES compartment', () => {
  beforeAll(() => {
    (
      globalThis as unknown as { repairIntrinsics(opts: object): void }
    ).repairIntrinsics({
      evalTaming: 'unsafeEval',
      stackFiltering: 'verbose',
      errorTaming: 'unsafe',
      consoleTaming: 'unsafe',
      errorTrapping: 'none',
      unhandledRejectionTrapping: 'none',
    });
  });

  it('removes every public API key when the plugin code does nothing special', () => {
    const sandbox = makeSandbox('');

    expect(() => sandbox.cleanGlobalThis()).not.toThrow();

    const keys = globalKeys(sandbox);
    expect(keys).not.toContain('penpot');
    expect(keys).not.toContain('Object');
    expect(keys).not.toContain('console');
  });

  it('does not throw when the plugin makes Object non-configurable', () => {
    const sandbox = makeSandbox(
      "Object.defineProperty(globalThis, 'Object', { configurable: false });",
    );

    expect(() => sandbox.cleanGlobalThis()).not.toThrow();
  });

  it('still deletes the keys after Object when Object cannot be deleted', () => {
    const sandbox = makeSandbox(
      "Object.defineProperty(globalThis, 'Object', { configurable: false });",
    );

    sandbox.cleanGlobalThis();

    const keys = globalKeys(sandbox);
    expect(keys).toContain('Object');
    expect(keys).not.toContain('Boolean');
    expect(keys).not.toContain('console');
    expect(keys).not.toContain('penpot');
  });

  it('does not throw when the plugin freezes the global object', () => {
    const sandbox = makeSandbox('Object.freeze(globalThis);');

    expect(() => sandbox.cleanGlobalThis()).not.toThrow();
  });

  it('does not throw when the plugin declares a top-level var named Object', () => {
    const sandbox = makeSandbox('var Object = 1;');

    expect(() => sandbox.cleanGlobalThis()).not.toThrow();
  });

  it('does not throw when the plugin declares a top-level function named Object', () => {
    const sandbox = makeSandbox('function Object() {}');

    expect(() => sandbox.cleanGlobalThis()).not.toThrow();
  });
});
