// Run with node --test tests/mobile-dashboard.test.cjs (no dependencies).
const {test} = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const {staticIds} = require('./standin-dom.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const STATIC = staticIds(html);
const full = html.split('<script>')[1].split('</script>')[0];
const script = full.slice(full.indexOf('// ---- Mobile sidebar'), full.indexOf('// ---- Routing'));

function setup(mobile = true) {
  const nodes = new Map(), listeners = {};
  const classes = new Set();
  const document = {activeElement: null, body: {classList: {toggle(name, on) { on ? classes.add(name) : classes.delete(name); }}},
    addEventListener(name, handler) { listeners[name] = handler; }};
  // The focus trap walks the sidebar's a[href]/button elements positionally (querySelectorAll),
  // never by id — so the stand-ins for them are plain focusables, not invented #ids.
  const focusable = () => ({attributes: {}, offsetParent: {}, focus() { document.activeElement = this; }});
  const focusables = [focusable(), focusable()];
  function $(sel) {
    // Strict for #id lookups, like the real page: an id the markup never contained is null.
    // Tag/class selectors (main, .top) pass through — the stand-in cannot know those.
    if (sel.startsWith('#') && !STATIC.has(sel.slice(1))) return null;
    if (!nodes.has(sel)) nodes.set(sel, {attributes: {}, inert: false, hidden: false, offsetParent: {},
      setAttribute(k, v) { this.attributes[k] = v; }, removeAttribute(k) { delete this.attributes[k]; },
      addEventListener(k, v) { this[k] = v; }, focus() { document.activeElement = this; },
      querySelectorAll() { return [$('#navClose'), ...focusables]; }});
    return nodes.get(sel);
  }
  const media = {matches: mobile, addEventListener(name, handler) { this.change = handler; }};
  const context = vm.createContext({$, document, matchMedia: () => media});
  vm.runInContext(script, context);
  return {$, document, classes, media, listeners, focusables, run: code => vm.runInContext(code, context)};
}

test('mobile navigation opens a modal sidebar and makes the background inaccessible', () => {
  const t = setup();
  assert.equal(t.$('#sidebar').inert, true);
  t.$('#navToggle').onclick();
  assert.equal(t.$('#sidebar').inert, false);
  assert.equal(t.$('#sidebar').attributes['aria-modal'], 'true');
  assert.equal(t.$('#navToggle').attributes['aria-expanded'], 'true');
  assert.equal(t.$('main').inert, true);
  assert.equal(t.$('.top').inert, true);
  assert.equal(t.$('#navBackdrop').hidden, false);
  assert.equal(t.document.activeElement, t.$('#navClose'));
});
test('outside tap, Escape and a link to the current page all dismiss the drawer', () => {
  const t = setup();
  for (const close of [() => t.$('#navBackdrop').onclick(), () => t.listeners.keydown({key: 'Escape', preventDefault() {}}),
    () => t.$('#sidebar').click({target: {closest: () => ({})}})]) {
    t.$('#navToggle').onclick(); close();
    assert.equal(t.$('#navToggle').attributes['aria-expanded'], 'false');
    assert.equal(t.$('#sidebar').inert, true);
    assert.equal(t.$('main').inert, false);
    assert.equal(t.document.activeElement, t.$('#navToggle'));
  }
});
test('keyboard focus stays in the open sidebar in both directions', () => {
  const t = setup(); t.$('#navToggle').onclick();
  const last = t.focusables.at(-1); // the sidebar's last focusable element
  last.focus();
  t.listeners.keydown({key: 'Tab', shiftKey: false, preventDefault() {}});
  assert.equal(t.document.activeElement, t.$('#navClose'), 'Tab past the last element wraps to the first');
  t.listeners.keydown({key: 'Tab', shiftKey: true, preventDefault() {}});
  assert.equal(t.document.activeElement, last, 'Shift+Tab past the first element wraps to the last');
});
test('resizing to desktop restores persistent navigation and unlocks the page', () => {
  const t = setup(); t.$('#navToggle').onclick();
  t.media.matches = false; t.media.change();
  assert.equal(t.$('#sidebar').inert, false);
  assert.equal(t.$('#sidebar').attributes['aria-hidden'], undefined);
  assert.equal(t.$('#sidebar').attributes['role'], undefined);
  assert.equal(t.$('main').inert, false);
  assert.equal(t.classes.has('nav-open'), false);
});
test('each page has one navigation entry, and no bottom tab bar', () => {
  assert.ok(!html.includes('class="tabbar"'));
  const nav = html.match(/<nav class="nav"[\s\S]*?<\/nav>/)[0];
  for (const page of ['dashboard', 'services', 'files', 'terminal', 'cluster', 'settings']) {
    assert.equal((nav.match(new RegExp(`data-tab="${page}"`, 'g')) || []).length, 1);
  }
});
test('mobile drawer avoids body scroll-container overflow and reveals visibility immediately on open', () => {
  assert.match(html, /body\s*\{[^}]*overflow-x:\s*clip;/);
  assert.doesNotMatch(html, /body\s*\{[^}]*overflow-x:\s*hidden;/);
  assert.match(html, /\.side\s*\{[^}]*visibility\s+0s\s+linear\s+\.2s/);
  assert.match(html, /\.nav-open\s+\.side\s*\{[^}]*visibility\s+0s/);
});
