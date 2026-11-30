import { expect } from '../framework/expect';
import { describe, test } from '../framework/registry';
import type { Board } from '@penpot/plugin-types';

// Pages, selection and flows.
// Most assertions use the active page (`currentPage`) and the scratch board so
// the user's file is left clean. Tests that create a page restore the active
// page and remove the created one afterwards.

describe('Pages', () => {
  test('currentPage exposes id and name', (ctx) => {
    const page = ctx.penpot.currentPage;
    expect(page).not.toBeNull();
    if (page) {
      expect(typeof page.id).toBe('string');
      expect(typeof page.name).toBe('string');
    }
  });

  test('page names are trimmed and cannot be blank', (ctx) => {
    const page = ctx.penpot.currentPage;
    expect(page).not.toBeNull();
    if (page) {
      expect(() => {
        page.name = '   ';
      }).toThrow();
      page.name = '  Trimmed page  ';
      expect(page.name).toBe('Trimmed page');
    }
  });

  test('createPage and openPage activate a new page', async (ctx) => {
    const original = ctx.penpot.currentPage;
    const page = ctx.penpot.createPage();
    page.name = 'plugin-test-page';
    expect(page.name).toBe('plugin-test-page');

    await ctx.penpot.openPage(page);
    const active = ctx.penpot.currentPage;
    expect(active && active.id).toBe(page.id);

    // Restore the originally active page and remove the created page so the
    // file is left clean.
    if (original) await ctx.penpot.openPage(original);
    page.remove();
    const pages = ctx.penpot.currentFile?.pages ?? [];
    expect(pages.some((p) => p.id === page.id)).toBe(false);
  });

  test('removing the active page activates another page', async (ctx) => {
    const original = ctx.penpot.currentPage;
    const page = ctx.penpot.createPage();
    await ctx.penpot.openPage(page);
    page.remove();
    // The switch to another page happens asynchronously; wait for it. Until it
    // lands the workspace is not ready, so `currentPage` can briefly be null.
    const start = Date.now();
    let active = ctx.penpot.currentPage;
    while ((!active || active.id === page.id) && Date.now() - start < 2000) {
      await new Promise((resolve) => setTimeout(resolve, 50));
      active = ctx.penpot.currentPage;
    }
    expect(active).not.toBeNull();
    expect(active && active.id).not.toBe(page.id);
    // The workspace activates the first remaining page; go back home.
    if (original) await ctx.penpot.openPage(original);
  });

  test('getShapeById finds a shape on the page', (ctx) => {
    const page = ctx.penpot.currentPage;
    expect(page).not.toBeNull();
    if (page) {
      const found = page.getShapeById(ctx.board.id);
      expect(found).not.toBeNull();
      expect(found && found.id).toBe(ctx.board.id);
    }
  });

  test('findShapes returns shapes on the page', (ctx) => {
    const rect = ctx.penpot.createRectangle();
    ctx.board.appendChild(rect);
    const page = ctx.penpot.currentPage;
    if (page) {
      expect(page.findShapes().length).toBeGreaterThan(0);
    }
  });

  test('page root is a shape', (ctx) => {
    const page = ctx.penpot.currentPage;
    if (page) {
      expect(page.root).toBeDefined();
      expect(typeof page.root.type).toBe('string');
    }
  });

  // Edge cases.
  test('page root cannot be removed', async (ctx) => {
    const page = ctx.penpot.currentPage;
    expect(page).not.toBeNull();
    if (page) {
      const root = page.root;
      expect(page.findShapes().some((s) => s.id === root.id)).toBe(true);
      expect(() => root.remove()).toThrow();
      await ctx.penpot.waitForLayoutUpdate();
      expect(page.root.id).toBe(root.id);
      expect(page.getShapeById(ctx.board.id)).not.toBeNull();
    }
  });

  test('getShapeById of an unknown id returns null', (ctx) => {
    const page = ctx.penpot.currentPage;
    expect(page).not.toBeNull();
    if (page) {
      const found = page.getShapeById('00000000-0000-0000-0000-0000000000ff');
      expect(found).toBeNull();
    }
  });

  test('getShapeById finds a just-created shape', (ctx) => {
    const rect = ctx.penpot.createRectangle();
    ctx.board.appendChild(rect);
    const page = ctx.penpot.currentPage;
    if (page) {
      const found = page.getShapeById(rect.id);
      expect(found).not.toBeNull();
      expect(found && found.id).toBe(rect.id);
    }
  });
});

describe('Selection', () => {
  test('selection can be set and read', (ctx) => {
    const rect = ctx.penpot.createRectangle();
    ctx.board.appendChild(rect);

    ctx.penpot.selection = [rect];
    expect(ctx.penpot.selection).toHaveLength(1);
    expect(ctx.penpot.selection[0].id).toBe(rect.id);
  });

  // Edge cases.
  test('assigning an empty selection clears it', (ctx) => {
    const rect = ctx.penpot.createRectangle();
    ctx.board.appendChild(rect);
    ctx.penpot.selection = [rect];
    ctx.penpot.selection = [];
    expect(ctx.penpot.selection).toHaveLength(0);
  });

  test('selecting the same shape twice keeps a single entry', (ctx) => {
    const rect = ctx.penpot.createRectangle();
    ctx.board.appendChild(rect);
    ctx.penpot.selection = [rect, rect];
    expect(ctx.penpot.selection).toHaveLength(1);
  });

  // The selection setter does not validate liveness: a removed shape reference
  // is still accepted into the selection (currently unvalidated).
  test('selection accepts a removed shape (currently unvalidated)', (ctx) => {
    const rect = ctx.penpot.createRectangle();
    ctx.board.appendChild(rect);
    rect.remove();
    ctx.penpot.selection = [rect];
    expect(ctx.penpot.selection.some((s) => s.id === rect.id)).toBe(true);
  });

  // A shape living on a non-active page cannot be selected on the current page;
  // the setter filters it out.
  test('selection ignores a shape from a non-active page', async (ctx) => {
    const original = ctx.penpot.currentPage;
    const page = ctx.penpot.createPage();
    await ctx.penpot.openPage(page);
    const other = ctx.penpot.createRectangle();
    if (original) await ctx.penpot.openPage(original);

    ctx.penpot.selection = [other];
    expect(ctx.penpot.selection.some((s) => s.id === other.id)).toBe(false);

    page.remove();
  });
});

describe('Flows', () => {
  test('createFlow defines a flow on a board', (ctx) => {
    const targetBoard = ctx.penpot.createBoard();
    ctx.board.appendChild(targetBoard);
    const page = ctx.penpot.currentPage;
    expect(page).not.toBeNull();
    if (page) {
      const flow = page.createFlow('plugin-flow', targetBoard);
      expect(flow.name).toBe('plugin-flow');
      expect(flow.startingBoard.id).toBe(targetBoard.id);
      expect(flow.page.id).toBe(page.id);
      expect(page.flows.length).toBeGreaterThan(0);
    }
  });

  test('flow name and starting board round-trip', (ctx) => {
    const first = ctx.penpot.createBoard();
    const second = ctx.penpot.createBoard();
    ctx.board.appendChild(first);
    ctx.board.appendChild(second);
    const page = ctx.penpot.currentPage;
    if (page) {
      const flow = page.createFlow('flow-a', first);
      flow.name = 'flow-b';
      flow.startingBoard = second;
      expect(flow.name).toBe('flow-b');
      expect(flow.startingBoard.id).toBe(second.id);
    }
  });

  test('flow can be removed', (ctx) => {
    const targetBoard = ctx.penpot.createBoard();
    ctx.board.appendChild(targetBoard);
    const page = ctx.penpot.currentPage;
    if (page) {
      const flow = page.createFlow('to-remove', targetBoard);
      const before = page.flows.length;
      flow.remove();
      expect(page.flows.length).toBe(before - 1);
    }
  });

  test('page.removeFlow removes a flow', (ctx) => {
    const targetBoard = ctx.penpot.createBoard();
    ctx.board.appendChild(targetBoard);
    const page = ctx.penpot.currentPage;
    if (page) {
      const flow = page.createFlow('to-remove-2', targetBoard);
      const before = page.flows.length;
      page.removeFlow(flow);
      expect(page.flows.length).toBe(before - 1);
    }
  });

  test('flows require a live, unused board on their page', (ctx) => {
    const page = ctx.penpot.currentPage;
    expect(page).not.toBeNull();
    if (page) {
      const rect = ctx.penpot.createRectangle();
      ctx.board.appendChild(rect);
      expect(() =>
        page.createFlow('rect-flow', rect as unknown as Board),
      ).toThrow();

      const removed = ctx.penpot.createBoard();
      ctx.board.appendChild(removed);
      removed.remove();
      expect(() => page.createFlow('removed-flow', removed)).toThrow();

      const target = ctx.penpot.createBoard();
      ctx.board.appendChild(target);
      const first = page.createFlow('first-flow', target);
      expect(() => page.createFlow('duplicate-flow', target)).toThrow();

      const secondTarget = ctx.penpot.createBoard();
      ctx.board.appendChild(secondTarget);
      const second = page.createFlow('second-flow', secondTarget);
      expect(() => {
        second.startingBoard = target;
      }).toThrow();
      expect(() => {
        second.startingBoard = removed;
      }).toThrow();
      first.remove();
      second.remove();
    }
  });

  test('flows reject a starting board from another page', async (ctx) => {
    const original = ctx.penpot.currentPage;
    expect(original).not.toBeNull();
    if (!original) return;

    const localBoard = ctx.penpot.createBoard();
    ctx.board.appendChild(localBoard);
    const flow = original.createFlow('cross-page-flow', localBoard);
    const otherPage = ctx.penpot.createPage();
    try {
      await ctx.penpot.openPage(otherPage);
      const otherBoard = ctx.penpot.createBoard();
      (otherPage.root as Board).appendChild(otherBoard);
      await ctx.penpot.openPage(original);

      expect(() => original.createFlow('foreign-flow', otherBoard)).toThrow();
      expect(() => {
        flow.startingBoard = otherBoard;
      }).toThrow();
    } finally {
      if (ctx.penpot.currentPage?.id !== original.id) {
        await ctx.penpot.openPage(original);
      }
      flow.remove();
      otherPage.remove();
    }
  });
});
