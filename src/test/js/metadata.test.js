import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";

const source = readFileSync(
    new URL("../../main/resources/static/js/metadata.js", import.meta.url),
    "utf8"
);

/** metadata.js is a plain page script, so it is evaluated here with stand-ins for its browser globals. */
const loadRegistry = (globals = {}) => {
    const scope = {window: {}, document: {addEventListener() {}}, ...globals};
    scope.window.PDFLib = scope.PDFLib;
    new Function(...Object.keys(scope), source)(...Object.values(scope));
    return scope.window.MetadataRegistry;
};

/** Like pdf-lib, refuses to load an encrypted document unless told to ignore the encryption. */
const fakePdfLib = ({encrypted}) => ({
    PDFDocument: {
        load: async (_bytes, options = {}) => {
            if (encrypted && !options.ignoreEncryption) {
                throw new Error("Input document to `PDFDocument.load` is encrypted.");
            }
            const noop = () => {};
            return {
                isEncrypted: encrypted,
                setTitle: noop,
                setAuthor: noop,
                setSubject: noop,
                setKeywords: noop,
                setProducer: noop,
                setCreator: noop,
                setCreationDate: noop,
                setModificationDate: noop,
                save: async () => new TextEncoder().encode("rewritten"),
            };
        },
    },
});

const pdfFile = () => new File(["original"], "report.pdf", {type: "application/pdf"});

test("an encrypted PDF is returned unchanged and reported as not stripped", async () => {
    const registry = loadRegistry({PDFLib: fakePdfLib({encrypted: true})});
    const file = pdfFile();

    const result = await registry.stripIfPossible(file);

    assert.equal(result.processedFile, file);
    assert.equal(result.stripped, false);
    assert.equal(result.wasModified, false);
    assert.equal(result.failureReason, "Strip failed");
});

test("an unencrypted PDF is rewritten", async () => {
    const registry = loadRegistry({PDFLib: fakePdfLib({encrypted: false})});

    const result = await registry.stripIfPossible(pdfFile());

    assert.equal(await result.processedFile.text(), "rewritten");
    assert.equal(result.stripped, true);
    assert.equal(result.failureReason, null);
});

const element = (tagName, attributeNames = []) => {
    const el = {
        tagName,
        attributes: attributeNames.map((name) => ({name})),
        removed: false,
        removeAttribute: (name) => {
            el.attributes = el.attributes.filter((attr) => attr.name !== name);
        },
        remove: () => {
            el.removed = true;
        },
    };
    return el;
};

/**
 * A document that answers "*" and lists of tag names. Any other selector throws, as a browser does
 * for attribute selectors with a wildcard for a name.
 */
const fakeSvgDocument = (elements) => {
    const querySelectorAll = (selector) => {
        if (selector === "*") return elements;
        if (!/^[a-z]+(, *[a-z]+)*$/.test(selector)) {
            throw new SyntaxError(`'${selector}' is not a valid selector.`);
        }
        const names = selector.split(",").map((name) => name.trim());
        return elements.filter((el) => names.includes(el.tagName));
    };
    return {
        querySelectorAll,
        querySelector: (selector) => querySelectorAll(selector)[0] ?? null,
        createTreeWalker: () => ({nextNode: () => null}),
    };
};

const svgRegistry = (doc) =>
    loadRegistry({
        DOMParser: class {
            parseFromString() {
                return doc;
            }
        },
        XMLSerializer: class {
            serializeToString() {
                return "<svg/>";
            }
        },
        NodeFilter: {SHOW_COMMENT: 128},
    });

const svgFile = () => new File(["<svg/>"], "drawing.svg", {type: "image/svg+xml"});

test("an SVG loses editor attributes and metadata but keeps the elements that carried them", async () => {
    const svg = element("svg", ["width", "sodipodi:docname", "inkscape:version"]);
    const layer = element("g", ["id", "inkscape:label", "inkscape:groupmode"]);
    const metadata = element("metadata");
    const title = element("title");
    const registry = svgRegistry(fakeSvgDocument([svg, layer, metadata, title]));

    const result = await registry.stripIfPossible(svgFile());

    assert.equal(result.failureReason, null);
    assert.equal(result.stripped, true);
    assert.deepEqual(svg.attributes.map((attr) => attr.name), ["width"]);
    assert.deepEqual(layer.attributes.map((attr) => attr.name), ["id"]);
    assert.equal(layer.removed, false);
    assert.equal(metadata.removed, true);
    assert.equal(title.removed, true);
});

test("a malformed SVG is returned unchanged and reported as not stripped", async () => {
    // DOMParser does not throw on bad XML; it returns a document holding a <parsererror> element.
    const registry = svgRegistry(fakeSvgDocument([element("svg"), element("parsererror")]));
    const file = svgFile();

    const result = await registry.stripIfPossible(file);

    assert.equal(result.processedFile, file);
    assert.equal(result.stripped, false);
    assert.equal(result.failureReason, "SVG strip failed");
});
