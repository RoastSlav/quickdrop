import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import vm from "node:vm";

const source = readFileSync(
    new URL("../../main/resources/static/js/fileView.js", import.meta.url), "utf8");

const element = (props = {}) => ({
    listeners: [],
    children: [],
    dataset: {},
    classList: {add() {}, remove() {}},
    addEventListener(type) {
        this.listeners.push(type);
    },
    appendChild(child) {
        this.children.push(child);
    },
    set innerHTML(_) {
        this.children = [];
    },
    remove() {},
    ...props,
});

/** Runs the file page's preview for one image, with just enough of a browser around it. */
async function previewImage(fileName, {requireManual = false} = {}) {
    const container = element({
        dataset: {
            previewUrl: "/file/preview/abc",
            previewImage: "true",
            fileName,
            requireManual: String(requireManual),
        },
    });
    const content = element();
    const downloadButton = element();
    const byId = {previewContainer: container, previewContent: content, downloadButton};
    const created = [];
    const fetched = [];

    const context = vm.createContext({
        window: {},
        document: {
            getElementById: (id) => byId[id] ?? null,
            createElement: () => {
                const el = element();
                created.push(el);
                return el;
            },
            addEventListener() {},
        },
        fetch: async (url) => {
            fetched.push(url);
            return {ok: true, blob: async () => ({})};
        },
        URL: {createObjectURL: () => "blob:preview", revokeObjectURL() {}},
    });
    vm.runInContext(source, context);
    await context.initPreview();

    return {image: created[0], downloadButton, fetched};
}

test("SVG preview loads from the preview URL and keeps the download link", async () => {
    const {image, downloadButton, fetched} = await previewImage("drawing.SVG");

    assert.equal(image.src, "/file/preview/abc");
    assert.deepEqual(fetched, []);
    assert.deepEqual(downloadButton.listeners, []);
});

test("SVG preview above the size limit asks for the manual preview", async () => {
    const {image} = await previewImage("drawing.svg", {requireManual: true});

    assert.equal(image.src, "/file/preview/abc?manual=true");
});

test("raster image preview is fetched once and reused for the download", async () => {
    const {image, downloadButton, fetched} = await previewImage("photo.png");

    assert.equal(image.src, "blob:preview");
    assert.deepEqual(fetched, ["/file/preview/abc"]);
    assert.deepEqual(downloadButton.listeners, ["click"]);
});
