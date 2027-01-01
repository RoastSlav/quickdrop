import test from "node:test";
import assert from "node:assert/strict";

// markdown.js binds to the libraries when it loads, so the stand-ins go in first.
const hooks = {};
const calls = [];
globalThis.marked = {parse: (text) => `<p>${text}</p>`};
globalThis.DOMPurify = {
    isSupported: true,
    addHook: (name, hook) => hooks[name] = hook,
    sanitize: (html, options) => {
        calls.push({html, options});
        return "clean";
    },
};
await import("../../main/resources/static/js/markdown.js");
const {QDMarkdown} = globalThis;

const classAfterSanitizing = (value) => {
    const data = {attrName: "class", attrValue: value, keepAttr: true};
    hooks.uponSanitizeAttribute({}, data);
    return data.keepAttr ? data.attrValue : null;
};

const inputNode = (type) => {
    const node = {
        nodeName: "INPUT",
        removed: false,
        attributes: {type},
        getAttribute: (name) => node.attributes[name] ?? null,
        setAttribute: (name, value) => node.attributes[name] = value,
        remove: () => node.removed = true,
    };
    return node;
};

test("render: returns only what the sanitizer produced", () => {
    assert.equal(QDMarkdown.render("hello"), "clean");
    assert.equal(calls.at(-1).html, "<p>hello</p>");
});

test("render: data attributes, styles and form controls are not allowed", () => {
    QDMarkdown.render("hello");
    const {options} = calls.at(-1);
    assert.equal(options.ALLOW_DATA_ATTR, false);
    assert.equal(options.SANITIZE_NAMED_PROPS, true);
    assert.ok(options.FORBID_ATTR.includes("style"));
    for (const tag of ["style", "form", "button", "select", "textarea", "label"]) {
        assert.ok(options.FORBID_TAGS.includes(tag), tag);
    }
});

test("render: only code language classes survive", () => {
    assert.equal(classAfterSanitizing("language-js"), "language-js");
    assert.equal(classAfterSanitizing("fixed inset-0 language-js"), "language-js");
    assert.equal(classAfterSanitizing("fixed inset-0"), null);
});

test("render: the only inputs kept are disabled checkboxes", () => {
    const checkbox = inputNode("checkbox");
    hooks.afterSanitizeAttributes(checkbox);
    assert.equal(checkbox.removed, false);
    assert.equal(checkbox.attributes.disabled, "");

    const password = inputNode("password");
    hooks.afterSanitizeAttributes(password);
    assert.equal(password.removed, true);
});

test("render: yields nothing rather than unsanitized HTML", () => {
    globalThis.DOMPurify.isSupported = false;
    assert.equal(QDMarkdown.render("hello"), null);
    globalThis.DOMPurify.isSupported = true;

    globalThis.marked.parse = () => {
        throw new Error("bad input");
    };
    assert.equal(QDMarkdown.render("hello"), null);
});
