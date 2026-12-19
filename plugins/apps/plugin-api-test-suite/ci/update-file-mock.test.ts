import { strict as assert } from 'node:assert';
import { readFileSync } from 'node:fs';
import { describe, it } from 'node:test';
import {
  createUpdateFileV2Response,
  UPDATE_FILE_ROUTE,
  UPDATE_FILE_V2_ROUTE,
} from './update-file-mock.ts';

describe('mocked persistence', () => {
  it('matches each RPC exactly, including query strings', () => {
    assert.match(
      'http://localhost/api/main/methods/update-file?id=1',
      UPDATE_FILE_ROUTE,
    );
    assert.doesNotMatch(
      'http://localhost/api/main/methods/update-file-v2?id=1',
      UPDATE_FILE_ROUTE,
    );
    assert.match(
      'http://localhost/api/main/methods/update-file-v2?id=1',
      UPDATE_FILE_V2_ROUTE,
    );
    assert.doesNotMatch(
      'http://localhost/api/main/methods/update-file-v2-other?id=1',
      UPDATE_FILE_V2_ROUTE,
    );
  });

  it('confirms consecutive saves with coherent Transit revisions and distinct IDs', () => {
    const first = JSON.parse(
      createUpdateFileV2Response(
        JSON.stringify(['^ ', '~:revn', 7, '~:vern', 3]),
      ),
    );
    const second = JSON.parse(
      createUpdateFileV2Response(JSON.stringify({ '~:revn': 8, '~:vern': 3 })),
    );
    for (const [answer, revn] of [
      [first, 7],
      [second, 8],
    ] as const) {
      assert.equal(answer['~:revn'], revn);
      assert.equal(answer['~:vern'], 3);
      assert.ok(!('~:saved-revn' in answer));
      assert.deepEqual(answer['~:recovery'], { '~:mode': '~:none' });
      assert.equal(answer['~:edit-matches-request'], true);
      assert.equal(answer['~:written'][0]['~:kind'], '~:edit');
      assert.equal(answer['~:written'][0]['~:revn'], revn + 1);
      assert.match(answer['~:written'][0]['~:id'], /^~u[0-9a-f-]{36}$/);
    }
    assert.notEqual(
      first['~:written'][0]['~:id'],
      second['~:written'][0]['~:id'],
    );
  });

  it('confirms the revision and vern in the mocked get-file fixture', () => {
    const file = JSON.parse(
      readFileSync(
        new URL('./fixtures/get-file.json', import.meta.url),
        'utf8',
      ),
    );
    const request = JSON.stringify({
      '~:id': file['~:id'],
      '~:revn': file['~:revn'],
      '~:vern': file['~:vern'],
      '~:commits': [{ '~:changes': [{ '~:type': '~:mod-obj' }] }],
    });
    const answer = JSON.parse(createUpdateFileV2Response(request));
    assert.equal(answer['~:vern'], file['~:vern']);
    assert.equal(answer['~:written'][0]['~:revn'], file['~:revn'] + 1);
  });
});
