import { expect } from '../framework/expect';
import { describe, test } from '../framework/registry';
import type { Board, Text } from '@penpot/plugin-types';
import type { TestContext } from '../framework/types';

// Text laid on a curve (Text.textPath). Needs the `text/path` file feature.

const arc = 'M 0 100 C 50 0 150 0 200 100';
const edges = 'M 0 0 L 200 0 M 0 80 L 200 120';

function text(ctx: TestContext): Text {
  const t = ctx.penpot.createText('Hello Penpot');
  if (!t) throw new Error('createText returned null');
  ctx.board.appendChild(t);
  return t;
}

describe('Text / Path', () => {
  test('textPath is null on flat text', (ctx) => {
    expect(text(ctx).textPath).toBeNull();
  });

  test('textPath follows a curve with offset and flip', (ctx) => {
    const t = text(ctx);
    t.textPath = { d: arc, startOffset: 0.25, flip: true };
    const tp = t.textPath;
    expect(tp).not.toBeNull();
    if (!tp) return;
    expect(tp.mode).toBe('follow');
    expect(tp.startOffset).toBe(0.25);
    expect(tp.flip).toBe(true);
    expect(tp.d.includes('C')).toBe(true);
    expect(t.growType).toBe('fixed');
  });

  test('textPath fills an envelope', (ctx) => {
    const t = text(ctx);
    t.textPath = { d: edges, mode: 'envelope' };
    expect(t.textPath?.mode).toBe('envelope');
    expect(t.textPath?.startOffset).toBe(undefined);
  });

  test('textPath set to null lays the text flat', (ctx) => {
    const t = text(ctx);
    t.textPath = { d: arc };
    t.textPath = null;
    expect(t.textPath).toBeNull();
  });

  test('textPath rejects an envelope with one open subpath', (ctx) => {
    const t = text(ctx);
    expect(() => {
      t.textPath = { d: arc, mode: 'envelope' };
    }).toThrow('envelope');
    expect(t.textPath).toBeNull();
  });

  test('textPath rejects an offset out of range', (ctx) => {
    const t = text(ctx);
    expect(() => {
      t.textPath = { d: arc, startOffset: 2 };
    }).toThrow('startOffset');
  });

  test('textPath rejects invalid path data', (ctx) => {
    const t = text(ctx);
    expect(() => {
      t.textPath = { d: 'not a path' };
    }).toThrow();
  });

  test('textPath rejects path data that is not a string', (ctx) => {
    const t = text(ctx);
    expect(() => {
      t.textPath = { d: 42 as unknown as string };
    }).toThrow("'d' must be valid SVG path data");
    expect(t.textPath).toBeNull();
  });

  test('textPath rejects an unknown mode', (ctx) => {
    const t = text(ctx);
    expect(() => {
      t.textPath = { d: arc, mode: 'spiral' as 'follow' };
    }).toThrow('mode');
    expect(t.textPath).toBeNull();
  });

  test('textPath rejects a flip that is not a boolean', (ctx) => {
    const t = text(ctx);
    expect(() => {
      t.textPath = { d: arc, flip: 'yes' as unknown as boolean };
    }).toThrow('flip');
    expect(t.textPath).toBeNull();
  });

  test('textPath rejects a text inside a component copy', (ctx) => {
    const board = ctx.penpot.createBoard();
    ctx.board.appendChild(board);
    board.appendChild(text(ctx));
    const source = ctx.penpot.library.local.createComponent([board]);
    const copy = source.instance() as Board;
    ctx.board.appendChild(copy);
    const copyText = copy.children[0] as Text;
    expect(copyText).toBeDefined();
    expect(() => {
      copyText.textPath = { d: arc };
    }).toThrow('component copy');
    expect(copyText.textPath).toBeNull();
  });
});
