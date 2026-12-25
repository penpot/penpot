import { randomUUID } from 'node:crypto';

export const UPDATE_FILE_ROUTE =
  /^https?:\/\/[^/?#]+\/api\/main\/methods\/update-file(?:\?.*)?$/;
export const UPDATE_FILE_V2_ROUTE =
  /^https?:\/\/[^/?#]+\/api\/main\/methods\/update-file-v2(?:\?.*)?$/;
export const UPDATE_FILE_RESPONSE = JSON.stringify({
  '~:revn': 1,
  '~:lagged': [],
});

// Only the top-level revision fields are needed; Transit encodes maps either
// as JSON objects or as arrays beginning with the map marker.
export function createUpdateFileV2Response(body: string): string {
  const value: unknown = JSON.parse(body);
  const params =
    Array.isArray(value) && value[0] === '^ '
      ? Object.fromEntries(
          Array.from({ length: (value.length - 1) / 2 }, (_, i) => [
            value[1 + i * 2],
            value[2 + i * 2],
          ]),
        )
      : (value as Record<string, unknown>);
  const revn = params['~:revn'];
  const vern = params['~:vern'];
  if (!Number.isInteger(revn) || !Number.isInteger(vern)) {
    throw new Error('Invalid update-file-v2 Transit revision fields');
  }
  const savedRevn = (revn as number) + 1;
  return JSON.stringify({
    '~:revn': revn,
    '~:vern': vern,
    '~:written': [
      { '~:id': `~u${randomUUID()}`, '~:revn': savedRevn, '~:kind': '~:edit' },
    ],
    '~:recovery': { '~:mode': '~:none' },
  });
}
