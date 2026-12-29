'use strict';
// Strict stand-in DOM for dashboard tests.
//
// An element exists only if the static markup contains it, or a render pass wrote it into
// another element's innerHTML — the browser's rule. Fabricating a node for any selector hides
// exactly the bug class that broke the Import & Export page on a phone with no modules (fixed
// in 20026): the page updated an element that conditional markup had not drawn, and a lenient
// stand-in answered as if it existed. Unknown "#id" selectors therefore answer null here, the
// same as document.querySelector.
//
// Use strictNodes(idsIn(staticMarkup)) in a test's vm context, assign richer stand-ins through
// nodes[...] or pre() when the code under test needs form elements, and let innerHTML writes
// register and unregister the ids they contain so a re-render drops what it no longer draws.

const ID_RE = /\sid="([^"']+)"/g;

/** Every id="…" in an HTML string — the static markup, or a render template's output. */
function idsIn(html) {
  const out = new Set();
  for (const m of String(html).matchAll(ID_RE)) out.add(m[1]);
  return out;
}

/** The ids the real dashboard markup ships with; the same slice dashboard-i18n.test.cjs reads. */
function staticIds(html) {
  return idsIn(html.slice(html.indexOf('<body'), html.indexOf('<script>\n')));
}

/**
 * [staticIds] is the set of ids in the document's static markup. Returns { $, nodes, pre, dynamic }:
 *  - $ (sel)  — the stand-in for sel; null for a "#id" the markup never contained and no render
 *               has drawn (browser behaviour). Non-"#" selectors get a cached fresh stand-in, as
 *               the real page queries attribute selectors the stand-in cannot know.
 *  - nodes    — the backing object; assign a richer stand-in directly (a form with .elements,
 *               a dialog with .showModal) before the code under test reads it.
 *  - pre(sel, node) — register node for sel and index the ids its innerHTML already holds.
 * Assigning innerHTML on any stand-in indexes the ids it contains and de-indexes the ones it
 * used to hold, so re-rendering without the import form drops its #eiFiles with it.
 */
function strictNodes(staticIds = new Set()) {
  const nodes = {};
  const dynamic = new Set();
  const owned = new WeakMap(); // stand-in -> the ids its current innerHTML contributes
  const reindex = (node, html) => {
    const prev = owned.get(node);
    if (prev) for (const id of prev) if (!staticIds.has(id)) dynamic.delete(id);
    const now = idsIn(html);
    owned.set(node, now);
    for (const id of now) dynamic.add(id);
  };
  const make = () => {
    const node = {
      _html: null, textContent: '', style: {}, value: '', checked: false, lang: '', dir: '',
      click() {}, focus() {}, remove() {}, append() {},
      closest: () => null, querySelector: () => null, querySelectorAll: () => [],
      getAttribute: () => null, setAttribute() {}, matches: () => false,
      showModal() {}, close() {},
    };
    let html = '';
    Object.defineProperty(node, 'innerHTML', {get: () => html, set: v => { html = String(v ?? ''); reindex(node, html); }});
    return node;
  };
  const $ = sel => {
    if (sel in nodes) return nodes[sel];
    if (typeof sel === 'string' && sel.startsWith('#')) {
      const id = sel.slice(1);
      if (!staticIds.has(id) && !dynamic.has(id)) return null; // the browser would say null too
    }
    nodes[sel] = make();
    return nodes[sel];
  };
  const pre = (sel, node) => { nodes[sel] = node; reindex(node, node.innerHTML || ''); return node; };
  return {$, nodes, pre, dynamic};
}

module.exports = {strictNodes, idsIn, staticIds};
