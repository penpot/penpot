import { Manifest } from './models/manifest.model.js';
import { manifestSchema } from './models/manifest.schema.js';

let resourceCacheTag: string | undefined;

export function setResourceCacheTag(tag: string | undefined) {
  resourceCacheTag = tag;
}

export function withResourceCacheBust(url: string): string {
  let parsed: URL;
  try {
    parsed = new URL(url, globalThis.location.href);
  } catch {
    return url;
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    return url;
  }

  const token =
    resourceCacheTag ??
    Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) =>
      byte.toString(16).padStart(2, '0'),
    ).join('');
  const hashIndex = url.indexOf('#');
  const beforeHash = hashIndex < 0 ? url : url.slice(0, hashIndex);
  const hash = hashIndex < 0 ? '' : url.slice(hashIndex);
  const separator = beforeHash.includes('?') ? '&' : '?';
  return `${beforeHash}${separator}__penpot_plugin_resource_cache_bust=${encodeURIComponent(token)}${hash}`;
}

export function getValidUrl(host: string, path: string): URL {
  return new URL(path, host);
}

export function prepareUrl(
  manifest: Manifest,
  url: string,
  params: object,
): string {
  const result = getValidUrl(manifest.host, url);
  for (const [k, v] of Object.entries(params)) {
    if (!result.searchParams.has(k)) {
      result.searchParams.set(k, v);
    }
  }

  if (manifest.version === undefined || manifest.version === 1) {
    return result.toString();
  } else if (manifest.version === 2) {
    const queryString = result.searchParams.toString();
    result.search = '';
    result.hash = `/?${queryString}`;
    return result.toString();
  } else {
    throw new Error('invalid manifest version');
  }
}

export async function loadManifest(url: string): Promise<Manifest> {
  try {
    const parsed = new URL(url, globalThis.location.href);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
      throw new Error('Plugin manifest URL must use HTTP or HTTPS');
    }

    const response = await fetch(withResourceCacheBust(url));
    const manifest: Manifest = await response.json();
    const parseResult = manifestSchema.safeParse(manifest);

    if (!parseResult.success) {
      throw new Error('Invalid plugin manifest');
    }

    return manifest;
  } catch (error) {
    console.error(error);
    throw error;
  }
}

export function loadManifestCode(manifest: Manifest): Promise<string> {
  if (!manifest.host && !manifest.code.startsWith('http')) {
    return Promise.resolve(manifest.code);
  }

  return fetch(getValidUrl(manifest.host, manifest.code)).then((response) => {
    if (response.ok) {
      return response.text();
    }

    throw new Error('Failed to load plugin code');
  });
}
