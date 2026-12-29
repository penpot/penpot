import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { Mousetrap } from "../index.js";
import { freshInstance, fire, makeKeyEvent, makeElement } from "./helpers.js";

describe("stopCallback", () => {
  function stopped(elementOver, eventOver = {}, combo = "ctrl+z") {
    const { mousetrap } = freshInstance();
    const event = makeKeyEvent({
      target: makeElement(elementOver),
      ...eventOver,
    });
    return mousetrap.stopCallback(event, event.target, combo);
  }

  it("stops inside form fields", () => {
    for (const tagName of ["INPUT", "SELECT", "TEXTAREA"]) {
      assert.equal(stopped({ tagName }), true, tagName);
    }
  });

  it("leaves Enter to a focused button and keeps the canvas shortcut", () => {
    const { mousetrap, target } = freshInstance();
    let calls = 0;
    mousetrap.bind("enter", () => {
      calls++;
    });

    const enter = { key: "Enter", code: "Enter" };
    fire(
      target,
      makeKeyEvent({ ...enter, target: makeElement({ tagName: "BUTTON" }) }),
    );
    assert.equal(calls, 0);

    fire(target, makeKeyEvent(enter));
    assert.equal(calls, 1);
  });

  it("allows Enter after a click even if keydown makes focus visible", () => {
    const { mousetrap, target } = freshInstance();
    let visible = false;
    const button = makeElement({ tagName: "BUTTON", matches: () => visible });
    const event = makeKeyEvent({ key: "Enter", code: "Enter", target: button });
    const focus = { type: "focusin", composedPath: () => [button] };
    assert.equal(mousetrap.stopCallback(event, button, "enter"), false);
    fire(target, focus);
    visible = true;
    assert.equal(mousetrap.stopCallback(event, button, "enter"), false);

    fire(target, focus);
    assert.equal(mousetrap.stopCallback(event, button, "enter"), true);
    target.activeElement = button;
    fire(target, {
      type: "pointerdown",
      button: 0,
      composedPath: () => [{ closest: () => button }],
    });
    assert.equal(mousetrap.stopCallback(event, button, "enter"), false);
  });

  it("keeps Enter on a keyboard-focused button after pointerdown on another button", () => {
    const { mousetrap, target } = freshInstance();
    let calls = 0;
    mousetrap.bind("enter", () => {
      calls++;
    });

    const focused = makeElement({ tagName: "BUTTON" });
    const other = makeElement({ tagName: "BUTTON" });
    target.activeElement = focused;
    fire(target, { type: "focusin", composedPath: () => [focused] });
    fire(target, {
      type: "pointerdown",
      button: 0,
      composedPath: () => [{ closest: () => other }],
    });

    fire(
      target,
      makeKeyEvent({ key: "Enter", code: "Enter", target: focused }),
    );
    assert.equal(calls, 0);
  });

  for (const [name, button] of [
    ["middle", 1],
    ["right", 2],
  ]) {
    it(`ignores ${name}-button pointerdown on a focused button`, () => {
      const { mousetrap, target } = freshInstance();
      let calls = 0;
      mousetrap.bind("enter", () => {
        calls++;
      });

      const focused = makeElement({ tagName: "BUTTON" });
      target.activeElement = focused;
      fire(target, { type: "focusin", composedPath: () => [focused] });
      fire(target, {
        type: "pointerdown",
        button,
        composedPath: () => [{ closest: () => focused }],
      });

      fire(
        target,
        makeKeyEvent({ key: "Enter", code: "Enter", target: focused }),
      );
      assert.equal(calls, 0);
    });
  }

  it("preserves button navigation and allows other shortcuts", () => {
    assert.equal(stopped({ tagName: "BUTTON" }, {}, "ctrl+enter"), false);
    assert.equal(stopped({ tagName: "BUTTON" }, {}, "shift+tab"), true);
    assert.equal(stopped({ tagName: "BUTTON" }, {}, "ctrl+z"), false);
    assert.equal(stopped({ tagName: "BUTTON" }, {}, undefined), false);
  });

  it("stops editable content", () => {
    assert.equal(stopped({ contentEditable: "true" }), true);
    assert.equal(stopped({ contentEditable: "plaintext-only" }), true);
    assert.equal(stopped({ contentEditable: "false" }), false);
    assert.equal(stopped({ contentEditable: "inherit" }), false);
  });

  it("lets events through on mousetrap-marked elements", () => {
    assert.equal(stopped({ className: "mousetrap" }), false);
    assert.equal(stopped({ className: "foo mousetrap bar" }), false);
    assert.equal(stopped({ dataset: { mousetrapDontStop: "" } }), false);
  });

  it("always lets keyup through", () => {
    assert.equal(stopped({ tagName: "INPUT" }, { type: "keyup" }), false);
  });

  it("retargets through composedPath in open shadow trees", () => {
    const inner = makeElement({ tagName: "DIV" });
    const event = makeKeyEvent({
      target: makeElement({ tagName: "INPUT" }),
      composedPath: () => [inner],
    });
    const { mousetrap } = freshInstance();
    assert.equal(mousetrap.stopCallback(event, event.target, "ctrl+z"), false);
  });

  it("dispatches shortcuts for document-like targets without a dataset", () => {
    const { mousetrap, target } = freshInstance();
    let calls = 0;
    mousetrap.bind("ctrl+z", () => {
      calls++;
    });
    fire(
      target,
      makeKeyEvent({ key: "z", code: "KeyZ", ctrlKey: true, target: {} }),
    );
    assert.equal(calls, 1);
  });

  it("dispatches shortcuts for SVG-like targets without a dataset", () => {
    const { mousetrap, target } = freshInstance();
    let calls = 0;
    mousetrap.bind("ctrl+z", () => {
      calls++;
    });
    fire(
      target,
      makeKeyEvent({
        key: "z",
        code: "KeyZ",
        ctrlKey: true,
        target: { tagName: "svg", className: { baseVal: "" } },
      }),
    );
    assert.equal(calls, 1);
  });

  it("dispatches shortcuts when the event has no target", () => {
    const { mousetrap, target } = freshInstance();
    let calls = 0;
    mousetrap.bind("ctrl+z", () => {
      calls++;
    });
    fire(
      target,
      makeKeyEvent({
        key: "z",
        code: "KeyZ",
        ctrlKey: true,
        target: undefined,
        srcElement: undefined,
      }),
    );
    assert.equal(calls, 1);
  });

  it("keeps the original input target when the composed path is empty", () => {
    const input = makeElement({ tagName: "INPUT" });
    const event = makeKeyEvent({ target: input, composedPath: () => [] });
    const { mousetrap } = freshInstance();
    assert.equal(mousetrap.stopCallback(event, input, "ctrl+z"), true);
  });

  it("uses srcElement when target is missing", () => {
    const { mousetrap, target } = freshInstance();
    let calls = 0;
    mousetrap.bind("ctrl+z", () => {
      calls++;
    });
    fire(
      target,
      makeKeyEvent({
        key: "z",
        code: "KeyZ",
        ctrlKey: true,
        target: undefined,
        srcElement: makeElement({ tagName: "INPUT" }),
      }),
    );
    assert.equal(calls, 0);
  });

  it("checks markers on the original target before retargeting", () => {
    const { mousetrap } = freshInstance();
    const innerInput = makeElement({ tagName: "INPUT" });
    const markedHost = makeElement({ className: "mousetrap" });
    const markedEvent = makeKeyEvent({
      target: markedHost,
      composedPath: () => [innerInput],
    });
    assert.equal(
      mousetrap.stopCallback(markedEvent, markedHost, "ctrl+z"),
      false,
    );

    const host = makeElement();
    const markedInnerInput = makeElement({
      tagName: "INPUT",
      dataset: { mousetrapDontStop: "" },
    });
    const event = makeKeyEvent({
      target: host,
      composedPath: () => [markedInnerInput],
    });
    assert.equal(mousetrap.stopCallback(event, host, "ctrl+z"), true);
  });

  it("gates dispatch end to end: typing in an input fires nothing", () => {
    const { mousetrap, target } = freshInstance();
    let calls = 0;
    mousetrap.bind("ctrl+z", () => {
      calls++;
    });
    fire(
      target,
      makeKeyEvent({
        key: "z",
        code: "KeyZ",
        ctrlKey: true,
        target: makeElement({ tagName: "INPUT" }),
      }),
    );
    assert.equal(calls, 0);
  });
});

describe("exports", () => {
  it("exposes the shared default instance", async () => {
    const mod = await import("../index.js");
    assert.equal(typeof mod.default.bind, "function");
    assert.equal(typeof mod.default.reset, "function");
  });

  it("constructs without a target in Node: no listeners, no throw", () => {
    const mousetrap = new Mousetrap();
    assert.deepEqual(mousetrap._callbacks, {});
  });

  it("wires keydown and keyup on the given target", async () => {
    const { Mousetrap: Klass } = await import("../index.js");
    const seen = [];
    const target = {
      addEventListener(type) {
        seen.push(type);
      },
    };
    new Klass(target);
    assert.deepEqual(seen, ["focusin", "pointerdown", "keydown", "keyup"]);
  });
});
