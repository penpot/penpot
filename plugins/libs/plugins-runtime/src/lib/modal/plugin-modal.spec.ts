import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import './plugin-modal.js';

type PointerLikeEvent = MouseEvent & { pointerId: number };

function createPointerEvent(
  type: string,
  init: Partial<PointerEventInit> = {},
): PointerLikeEvent {
  const event = new MouseEvent(type, {
    bubbles: true,
    cancelable: true,
    clientX: init.clientX ?? 0,
    clientY: init.clientY ?? 0,
    button: init.button ?? 0,
  }) as PointerLikeEvent;

  Object.defineProperty(event, 'pointerId', {
    configurable: true,
    value: init.pointerId ?? 1,
  });

  return event;
}

describe('PluginModalElement', () => {
  let setPointerCaptureSpy: ReturnType<typeof vi.fn>;
  let releasePointerCaptureSpy: ReturnType<typeof vi.fn>;
  let hasPointerCaptureSpy: ReturnType<typeof vi.fn>;
  let originalSetPointerCapture: typeof HTMLElement.prototype.setPointerCapture;
  let originalReleasePointerCapture: typeof HTMLElement.prototype.releasePointerCapture;
  let originalHasPointerCapture: typeof HTMLElement.prototype.hasPointerCapture;

  beforeEach(() => {
    originalSetPointerCapture = HTMLElement.prototype.setPointerCapture;
    originalReleasePointerCapture = HTMLElement.prototype.releasePointerCapture;
    originalHasPointerCapture = HTMLElement.prototype.hasPointerCapture;

    setPointerCaptureSpy = vi.fn();
    releasePointerCaptureSpy = vi.fn();
    hasPointerCaptureSpy = vi.fn().mockReturnValue(true);

    Object.defineProperty(HTMLElement.prototype, 'setPointerCapture', {
      configurable: true,
      value: setPointerCaptureSpy,
    });
    Object.defineProperty(HTMLElement.prototype, 'releasePointerCapture', {
      configurable: true,
      value: releasePointerCaptureSpy,
    });
    Object.defineProperty(HTMLElement.prototype, 'hasPointerCapture', {
      configurable: true,
      value: hasPointerCaptureSpy,
    });
  });

  afterEach(() => {
    document.body.innerHTML = '';
    Object.defineProperty(HTMLElement.prototype, 'setPointerCapture', {
      configurable: true,
      value: originalSetPointerCapture,
    });
    Object.defineProperty(HTMLElement.prototype, 'releasePointerCapture', {
      configurable: true,
      value: originalReleasePointerCapture,
    });
    Object.defineProperty(HTMLElement.prototype, 'hasPointerCapture', {
      configurable: true,
      value: originalHasPointerCapture,
    });
    vi.restoreAllMocks();
  });

  it('should not start dragging on close button pointerdown', () => {
    const modal = document.createElement('plugin-modal');
    modal.setAttribute('title', 'Test modal');
    modal.setAttribute('iframe-src', 'about:blank');
    document.body.appendChild(modal);

    const shadow = modal.shadowRoot;
    expect(shadow).toBeTruthy();

    const wrapper = shadow?.querySelector<HTMLElement>('.wrapper');
    const closeButton = shadow?.querySelector<HTMLElement>('button');

    expect(wrapper).toBeTruthy();
    expect(closeButton).toBeTruthy();

    closeButton?.dispatchEvent(
      createPointerEvent('pointerdown', {
        pointerId: 11,
        button: 0,
      }),
    );

    expect(wrapper?.classList.contains('is-dragging')).toBe(false);
    expect(setPointerCaptureSpy).not.toHaveBeenCalled();

    modal.remove();
  });

  it('should resize from its own grip, not move', () => {
    const modal = document.createElement('plugin-modal');
    modal.setAttribute('title', 'Test modal');
    modal.setAttribute('iframe-src', 'about:blank');
    document.body.appendChild(modal);

    const wrapper = modal.shadowRoot?.querySelector<HTMLElement>('.wrapper');
    const grip = modal.shadowRoot?.querySelector<HTMLElement>(
      '.wrapper > .resize-handle',
    );
    expect(grip).toBeTruthy();
    if (!wrapper || !grip) return;
    wrapper.style.width = '300px';
    wrapper.style.height = '400px';

    grip.dispatchEvent(
      createPointerEvent('pointerdown', { clientX: 100, clientY: 100 }),
    );
    expect(wrapper.classList.contains('is-resizing')).toBe(true);
    grip.dispatchEvent(
      createPointerEvent('pointermove', { clientX: 140, clientY: 70 }),
    );
    expect([wrapper.style.width, wrapper.style.height]).toEqual([
      '340px',
      '370px',
    ]);
    expect(wrapper.style.transform).toBe('');

    grip.dispatchEvent(createPointerEvent('pointerup'));
    expect(wrapper.classList.contains('is-resizing')).toBe(false);

    modal.remove();
  });

  it.each(['pointercancel', 'lostpointercapture'])(
    'should clear the resizing state on %s',
    (type) => {
      const modal = document.createElement('plugin-modal');
      modal.setAttribute('title', 'Test modal');
      modal.setAttribute('iframe-src', 'about:blank');
      document.body.appendChild(modal);

      const wrapper = modal.shadowRoot?.querySelector<HTMLElement>('.wrapper');
      const grip = modal.shadowRoot?.querySelector<HTMLElement>(
        '.wrapper > .resize-handle',
      );
      expect(grip).toBeTruthy();
      if (!wrapper || !grip) return;
      wrapper.style.width = '300px';
      wrapper.style.height = '400px';

      grip.dispatchEvent(
        createPointerEvent('pointerdown', { clientX: 100, clientY: 100 }),
      );
      expect(wrapper.classList.contains('is-resizing')).toBe(true);

      grip.dispatchEvent(createPointerEvent(type));
      expect(wrapper.classList.contains('is-resizing')).toBe(false);

      grip.dispatchEvent(
        createPointerEvent('pointermove', { clientX: 140, clientY: 70 }),
      );
      expect([wrapper.style.width, wrapper.style.height]).toEqual([
        '300px',
        '400px',
      ]);

      modal.remove();
    },
  );

  it('should set iframe allow attribute for clipboard permissions', () => {
    const modal = document.createElement('plugin-modal');
    modal.setAttribute('title', 'Test modal');
    modal.setAttribute('iframe-src', 'about:blank');
    modal.setAttribute('allow-clipboard-read', 'true');
    modal.setAttribute('allow-clipboard-write', 'true');
    document.body.appendChild(modal);

    const iframe = modal.shadowRoot?.querySelector('iframe');
    expect(iframe).toBeTruthy();
    expect(iframe?.allow).toContain('clipboard-read');
    expect(iframe?.allow).toContain('clipboard-write');

    modal.remove();
  });

  it('should not set clipboard allow attributes when permissions are absent', () => {
    const modal = document.createElement('plugin-modal');
    modal.setAttribute('title', 'Test modal');
    modal.setAttribute('iframe-src', 'about:blank');
    document.body.appendChild(modal);

    const iframe = modal.shadowRoot?.querySelector('iframe');
    expect(iframe).toBeTruthy();
    expect(iframe?.allow).toBe('');

    modal.remove();
  });

  it('should dispatch close event when close button is clicked', () => {
    const modal = document.createElement('plugin-modal');
    modal.setAttribute('title', 'Test modal');
    modal.setAttribute('iframe-src', 'about:blank');

    const onClose = vi.fn();
    modal.addEventListener('close', onClose);
    document.body.appendChild(modal);

    const closeButton = modal.shadowRoot?.querySelector<HTMLElement>('button');
    expect(closeButton).toBeTruthy();

    closeButton?.dispatchEvent(
      new MouseEvent('click', {
        bubbles: true,
        cancelable: true,
      }),
    );

    expect(onClose).toHaveBeenCalledTimes(1);

    modal.remove();
  });
});
