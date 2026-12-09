import assert from "node:assert/strict";
import test from "node:test";
import { restartRefusal } from "./CljEvalTool";

test("restart-all is refused in both JVMs, in any spelling", () => {
    for (const code of ["(restart-all)", "(user/restart-all)", "(do (app.main/restart-all))"]) {
        assert.match(restartRefusal(code, "test") ?? "", /restart-all/);
        assert.match(restartRefusal(code, "backend") ?? "", /restart-all/);
    }
});

test("restart is refused in the test JVM and allowed in the backend", () => {
    assert.match(restartRefusal("(user/restart)", "test") ?? "", /dev backend/);
    assert.match(restartRefusal("(#'user/restart)", "test") ?? "", /dev backend/);
    assert.equal(restartRefusal("(user/restart)", "backend"), null);
});

test("names that only start with restart pass", () => {
    assert.equal(restartRefusal("(restart-count 1)", "test"), null);
    assert.equal(restartRefusal("(app.rpc/restartable? x)", "test"), null);
});
