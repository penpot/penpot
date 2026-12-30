import { testMockedFileFixture } from '../../../ci/update-file-mock.test.ts';

testMockedFileFixture(new URL('./fixtures/get-file.json', import.meta.url));
