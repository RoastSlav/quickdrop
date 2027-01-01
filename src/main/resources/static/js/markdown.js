/**
 * Renders user-written markdown to HTML that is safe to assign to innerHTML. Exposes
 * window.QDMarkdown; requires marked and DOMPurify to be loaded first.
 */
(function (global) {
    // htmx treats data-hx-* like hx-*, so data-* cannot be allowed through. Styles and form
    // controls would let a paste restyle the page or imitate its own controls.
    const SANITIZE_OPTIONS = {
        ALLOW_DATA_ATTR: false,
        SANITIZE_NAMED_PROPS: true,
        FORBID_TAGS: ['style', 'form', 'button', 'select', 'option', 'optgroup', 'textarea',
            'label', 'fieldset', 'legend', 'datalist'],
        FORBID_ATTR: ['style'],
    };

    const purifier = global.DOMPurify;
    const isAvailable = () => typeof global.marked?.parse === 'function' && purifier?.isSupported === true;

    // Classes resolve against the app's own stylesheet; code blocks only need their language.
    purifier?.addHook?.('uponSanitizeAttribute', (node, data) => {
        if (data.attrName !== 'class') return;
        data.attrValue = data.attrValue.split(/\s+/).filter((name) => name.startsWith('language-')).join(' ');
        data.keepAttr = data.attrValue !== '';
    });

    // Task lists are the only inputs markdown produces.
    purifier?.addHook?.('afterSanitizeAttributes', (node) => {
        if (node.nodeName !== 'INPUT') return;
        if (node.getAttribute('type') === 'checkbox') node.setAttribute('disabled', '');
        else node.remove();
    });

    /** @returns {string|null} sanitized HTML, or null when it cannot be produced safely */
    function render(text) {
        if (!isAvailable()) return null;
        try {
            return purifier.sanitize(global.marked.parse(text, {gfm: true, breaks: true}), SANITIZE_OPTIONS);
        } catch (_) {
            return null;
        }
    }

    global.QDMarkdown = {isAvailable, render};
})(globalThis);
