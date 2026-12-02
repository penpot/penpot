import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Context } from '@penpot/plugin-types';
import { loadManifest, setResourceCacheTag } from './parse-manifest.js';
import { createPluginManager } from './plugin-manager.js';
import { ɵloadPluginByUrl } from './load-plugin.js';
import './modal/plugin-modal.js';

const key = '__penpot_plugin_resource_cache_bust';
const manifest = {
  pluginId: 'test',
  name: 'Test',
  host: 'https://plugins.example/sub/',
  code: 'inline code',
  permissions: [],
};

afterEach(() => {
  setResourceCacheTag(undefined);
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  document.body.replaceChildren();
});

describe('manifest requests', () => {
  it('uses the configured build tag across requests and changes it for a new build', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ json: async () => manifest });
    vi.stubGlobal('fetch', fetchMock);
    setResourceCacheTag('build /1');
    await loadManifest('/manifest.json');
    await loadManifest('/manifest.json');
    setResourceCacheTag('build-2');
    await loadManifest('/manifest.json');

    expect(
      new URL(fetchMock.mock.calls[0][0], location.href).searchParams.get(key),
    ).toBe('build /1');
    expect(
      new URL(fetchMock.mock.calls[1][0], location.href).searchParams.get(key),
    ).toBe('build /1');
    expect(
      new URL(fetchMock.mock.calls[2][0], location.href).searchParams.get(key),
    ).toBe('build-2');
  });
  it('appends a fresh query value without changing the manifest or existing URL components', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ json: async () => manifest });
    vi.stubGlobal('fetch', fetchMock);
    const url = `https://plugins.example/manifest.json?value=a%2Fb&${key}=original#route`;

    expect(await loadManifest(url)).toEqual(manifest);
    expect(await loadManifest(url)).toEqual(manifest);
    const first = new URL(fetchMock.mock.calls[0][0]);
    const second = new URL(fetchMock.mock.calls[1][0]);
    expect(first.searchParams.get('value')).toBe('a/b');
    expect(first.hash).toBe('#route');
    expect(first.searchParams.getAll(key)).toHaveLength(2);
    expect(first.searchParams.getAll(key)[0]).toBe('original');
    expect(first.searchParams.getAll(key)[1]).not.toBe(
      second.searchParams.getAll(key)[1],
    );
  });

  it('preserves invalid manifest and network errors', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {});
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({ json: async () => ({}) }),
    );
    await expect(
      loadManifest('https://plugins.example/manifest.json'),
    ).rejects.toThrow('Invalid plugin manifest');
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        json: async () => ({
          ...manifest,
          permissions: ['invalid:permission'],
        }),
      }),
    );
    await expect(
      loadManifest('https://plugins.example/manifest.json'),
    ).rejects.toThrow('Invalid plugin manifest');
    const failure = new Error('network failure');
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(failure));
    await expect(
      loadManifest('https://plugins.example/manifest.json'),
    ).rejects.toBe(failure);
  });

  it('versions requests through the public load-by-URL entry point', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ json: async () => manifest });
    vi.stubGlobal('fetch', fetchMock);
    await ɵloadPluginByUrl('/manifest.json?x=1#fragment');
    const requested = new URL(fetchMock.mock.calls[0][0], location.href);
    expect(requested.searchParams.get('x')).toBe('1');
    expect(requested.searchParams.get(key)).toBeTruthy();
    expect(requested.hash).toBe('#fragment');
  });

  it('rejects data manifest URLs without fetching', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    vi.spyOn(console, 'error').mockImplementation(() => {});

    await expect(
      loadManifest('data:application/json,%7B%7D'),
    ).rejects.toThrow();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('rejects blob manifest URLs without fetching', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    vi.spyOn(console, 'error').mockImplementation(() => {});

    await expect(
      loadManifest('blob:https://plugins.example/id'),
    ).rejects.toThrow();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('rejects file manifest URLs without fetching', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    vi.spyOn(console, 'error').mockImplementation(() => {});

    await expect(loadManifest('file:///manifest.json')).rejects.toThrow();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('rejects malformed manifest URLs without fetching', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const errorLog = vi.spyOn(console, 'error').mockImplementation(() => {});

    await expect(loadManifest('http://[invalid')).rejects.toThrow();
    expect(fetchMock).not.toHaveBeenCalled();
    expect(errorLog).toHaveBeenCalledOnce();
  });

  it('loads HTTP manifest URLs', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ json: async () => manifest });
    vi.stubGlobal('fetch', fetchMock);

    expect(await loadManifest('http://plugins.example/manifest.json')).toEqual(
      manifest,
    );
    expect(new URL(fetchMock.mock.calls[0][0]).protocol).toBe('http:');
  });

  it('loads relative manifest URLs', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ json: async () => manifest });
    vi.stubGlobal('fetch', fetchMock);

    expect(await loadManifest('/manifest.json?x=1#route')).toEqual(manifest);
    const requested = new URL(fetchMock.mock.calls[0][0], location.href);
    expect(requested.pathname).toBe('/manifest.json');
    expect(requested.searchParams.get('x')).toBe('1');
    expect(requested.searchParams.get(key)).toBeTruthy();
    expect(requested.hash).toBe('#route');
  });
});

describe('UI navigation', () => {
  const context = {
    theme: 'dark',
    addListener: () => Symbol(),
    removeListener: () => {},
  } as unknown as Context;

  it.each([1, 2])(
    'uses the configured build tag for v%i UI navigations',
    async (version) => {
      setResourceCacheTag('build /1');
      const manager = await createPluginManager(
        context,
        { ...manifest, host: '', version },
        () => {},
        () => {},
      );
      manager.manifest.host = location.origin;
      manager.openModal('Test', '/first');
      const first = new URL(
        manager.getModal()!.shadowRoot!.querySelector('iframe')!.src,
      );
      manager.openModal('Other', '/second');
      const second = new URL(
        manager.getModal()!.shadowRoot!.querySelector('iframe')!.src,
      );
      expect(first.searchParams.get(key)).toBe('build /1');
      expect(second.searchParams.get(key)).toBe('build /1');
      manager.close();
    },
  );

  it.each([1, 2])(
    'versions actual iframe requests for manifest v%i and keeps same-modal idempotence',
    async (version) => {
      const manager = await createPluginManager(
        context,
        { ...manifest, host: '', version },
        () => {},
        () => {},
      );
      // A manifest hosted by Penpot may open its own origin.
      const base = `${location.origin}/plugins/sub/`;
      manager.manifest.host = base;
      const path = `ui.html?value=a%2Fb&${key}=original#old`;
      manager.openModal('Test', path);
      const modal = manager.getModal()!;
      const first = new URL(modal.shadowRoot!.querySelector('iframe')!.src);
      expect(first.pathname).toBe('/plugins/sub/ui.html');
      if (version === 1) {
        expect(first.searchParams.get('value')).toBe('a/b');
        expect(first.searchParams.getAll(key)[0]).toBe('original');
        expect(first.hash).toBe('#old');
      } else {
        expect(first.hash).toContain('value=a%2Fb');
        expect(first.hash).toContain(`${key}=original`);
        expect(first.hash).toContain('theme=dark');
      }
      const token = first.searchParams.getAll(key).at(-1);
      expect(token).toBeTruthy();
      if (version === 1) expect(first.searchParams.getAll(key)).toHaveLength(2);
      manager.openModal('Test', path);
      expect(manager.getModal()).toBe(modal);
      expect(modal.shadowRoot!.querySelector('iframe')!.src).toBe(first.href);
      manager.openModal(
        'Other',
        'https://external.example/other.html?x=1#route',
      );
      const second = new URL(
        manager.getModal()!.shadowRoot!.querySelector('iframe')!.src,
      );
      expect(second.origin).toBe('https://external.example');
      expect(second.searchParams.get(key)).not.toBe(token);
      manager.close();
      const reopened = await createPluginManager(
        context,
        { ...manifest, host: '', version },
        () => {},
        () => {},
      );
      reopened.manifest.host = base;
      reopened.openModal('Test', path);
      const reopenedUrl = new URL(
        reopened.getModal()!.shadowRoot!.querySelector('iframe')!.src,
      );
      expect(reopenedUrl.searchParams.getAll(key).at(-1)).not.toBe(token);
      reopened.close();
    },
  );

  it('rejects an external plugin navigating to Penpot origin', async () => {
    const manager = await createPluginManager(
      context,
      { ...manifest, host: '' },
      () => {},
      () => {},
    );
    manager.manifest.host = manifest.host;
    expect(() =>
      manager.openModal('Blocked', `${location.origin}/private`),
    ).toThrow("Plugin UI URL must not point to Penpot's own domain");
    expect(manager.getModal()).toBeNull();
    manager.close();
  });

  it('does not append a query to a non-HTTP UI URL', async () => {
    const manager = await createPluginManager(
      context,
      { ...manifest, host: '' },
      () => {},
      () => {},
    );
    manager.manifest.host = location.origin;
    manager.openModal('Inline', 'data:text/html,hello');
    expect(manager.getModal()!.shadowRoot!.querySelector('iframe')!.src).toBe(
      'data:text/html,hello?theme=dark',
    );
    manager.close();
  });
});
