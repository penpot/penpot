import assert from "node:assert/strict";
import test from "node:test";
import { PenpotUtils } from "./PenpotUtils.ts";

const mockShape = { id: "target-id" };

(globalThis as any).penpot = {
    currentFile: {
        pages: [
            {
                getShapeById: () => null,
                get root() {
                    assert.fail("unexpected tree traversal");
                },
            },
            {
                getShapeById: (id: string) => (id === "target-id" ? mockShape : null),
                get root() {
                    assert.fail("unexpected tree traversal");
                },
            },
        ],
    },
};

test("findShapeById returns shape from second page", () => {
    const result = PenpotUtils.findShapeById("target-id");
    assert.strictEqual(result, mockShape);
});

test("findShapeById returns null for missing ID", () => {
    const result = PenpotUtils.findShapeById("non-existent-id");
    assert.strictEqual(result, null);
});
