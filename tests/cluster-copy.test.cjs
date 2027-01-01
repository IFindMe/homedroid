'use strict';
// The Cluster page's copy dialog (placeApp): the standard options — container image, app data,
// library — always appear, greyed out when the module has nothing of that kind, and the Copy
// button stays disabled until at least one offered option is picked. The copy never touches the
// source phone. Render against the strict stand-in DOM, copy parity in four languages, and the
// mock's /api/modules/<id>/copy semantics.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const dialogCode = slice('/** Picks phones for copying', '/** The cluster pairing code');
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const esc = s => String(s ?? '').replace(/[&<>"']/g, ch => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[ch]));
const DEN = 'q3f8d2c6e1a7', SELF = 'p7c1e0a2b9d4';

// ---- the dialog render ----------------------------------------------------------------------------

/** Builds the stand-in page around placeApp: #modal/#modalForm are static markup ids. */
function openDialog(id, phones) {
  const requests = [];
  const dlg = {returnValue: '', showModal() { this.open = true; }, onclose: null};
  // #placeOk only exists once the dialog markup is in the form; a strict stand-in must not invent it.
  let okBtn = null;
  const form = {
    _html: '',
    set innerHTML(h) {
      this._html = h;
      okBtn = null;
      const m = h.match(/<button[^>]*id="placeOk"[^>]*>/);
      if (m) okBtn = {disabled: /disabled/.test(m[0])};
      const els = {};
      for (const cm of h.matchAll(/<input type="checkbox" name="(\w+)"( checked)?( disabled)?/g)) {
        els[cm[1]] = {checked: Boolean(cm[2]), disabled: Boolean(cm[3]), onchange: null};
      }
      const select = name => {
        const el = {value: '', _html: '', set innerHTML(o) { this._html = o; const vs = [...o.matchAll(/<option value="([^"]+)"/g)].map(x => x[1]); this.value = vs[0] ?? '-'; }};
        return el;
      };
      els.from = h.includes('name="from"') ? {value: '', onchange: null} : undefined;
      els.to = select('to');
      this.elements = new Proxy(els, {
        get(target, prop) { return prop in target ? target[prop] : undefined; },
        has() { return true; },
      });
      // setHTML() writes options into f.to after the form exists; mirror that here.
      this._setHTML = el => { el.innerHTML = el._html ?? ''; };
    },
    get innerHTML() { return this._html; },
    get elements() { return this._elements; },
    set elements(v) { this._elements = v; },
  };
  // setHTML on the stand-in: store and re-parse selects so f.to.value follows the options.
  const setHTML = (el, h) => { el.innerHTML = h; };
  const $ = sel => sel === '#modal' ? dlg : sel === '#modalForm' ? form : sel === '#placeOk' ? okBtn : null;
  const ctx = vm.createContext({
    $, setHTML, esc,
    t: (x, ...args) => String(x).replace(/%(\d)/g, (m, i) => args[i - 1] ?? m),
    api: async (route, opts = {}) => { requests.push({route, opts}); return {}; },
    run: async (p, msg) => { requests.push({run: msg ?? p}); },
    placement: {at: 0, phones},
    cluster: {self: {id: SELF}},
  });
  vm.runInContext(`${dialogCode}\nthis.placeApp = placeApp;`, ctx);
  ctx.placeApp(id);
  return {requests, dlg, form, ok: () => okBtn, html: () => form.innerHTML};
}

const app = (over = {}) => ({id: 'audiobookshelf', name: 'Audiobookshelf', installed: true, enabled: true, hasImages: true, storageLabel: 'Media library', ...over});
const placementFor = (selfApps, denApps) => [
  {id: null, name: 'Pixel 8 Pro', online: true, modules: {apps: selfApps}},
  {id: DEN, name: 'Den phone', online: true, modules: {apps: denApps}},
];

test('the copy dialog offers every option, greyed out when the module has none', () => {
  const a = openDialog('audiobookshelf', placementFor([app()], [app({id: 'audiobookshelf', installed: false, enabled: false})]));
  const h = a.html();
  // All three options appear for a module that has all three kinds of thing.
  assert.match(h, /name="image" checked/);
  assert.match(h, /name="data" checked/);
  assert.match(h, /name="library" checked/);
  assert.match(h, /Also copy the media library/);
  assert.match(h, /The copy installs and starts Audiobookshelf here and leaves the old phone alone/);
  assert.doesNotMatch(h, /removeSource|Remove it from the old phone/);
  assert.match(h, /id="placeOk" disabled/); // markup starts disabled; the gate opens it below
  // The gate opens it while an offered option is checked.
  assert.equal(a.ok().disabled, false);

  // A module without a library folder: the option stays visible but greyed out and uncheckable.
  const b = openDialog('audiobookshelf', placementFor([app({storageLabel: null})], [app({id: 'audiobookshelf', installed: false, enabled: false})]));
  assert.match(b.html(), /class="check dim"><input type="checkbox" name="library" disabled/);
  assert.match(b.html(), /This module has no library folder\./);
  b.form.elements.library.checked = false; // a disabled box is never checked
  b.form.elements.library.onchange();
  assert.equal(b.ok().disabled, false); // image + data still offered

  // An apk module: no image and no library — only data is offered.
  const c = openDialog('audiobookshelf', placementFor([app({hasImages: false, storageLabel: null})], [app({id: 'audiobookshelf', installed: false, enabled: false})]));
  assert.match(c.html(), /class="check dim"><input type="checkbox" name="image" disabled/);
  assert.match(c.html(), /This module has no container image to copy\./);
  assert.match(c.html(), /name="data" checked/);
  assert.equal(c.ok().disabled, false);
});

test('Copy stays grey until at least one offered option is picked', () => {
  const a = openDialog('audiobookshelf', placementFor([app()], [app({id: 'audiobookshelf', installed: false, enabled: false})]));
  const f = a.form.elements;
  for (const n of ['image', 'data', 'library']) { f[n].checked = false; f[n].onchange(); }
  assert.equal(a.ok().disabled, true, 'nothing picked: Copy stays grey');
  f.library.checked = true; f.library.onchange();
  assert.equal(a.ok().disabled, false, 'one picked: Copy pressable');
  f.library.checked = false; f.library.onchange();
  assert.equal(a.ok().disabled, true);
});

test('submitting posts the picked options to the copy endpoint and leaves the source alone', () => {
  const a = openDialog('audiobookshelf', placementFor([app()], [app({id: 'audiobookshelf', installed: false, enabled: false})]));
  const f = a.form.elements;
  f.library.checked = true; f.library.onchange();
  f.image.checked = false; f.image.onchange();
  a.dlg.returnValue = 'ok';
  a.dlg.onclose();
  assert.equal(a.requests[0].route, 'modules/audiobookshelf/copy');
  assert.equal(a.requests[0].opts.at, DEN);
  // The vm realm builds the body, so compare fields rather than by deep equality.
  const body = a.requests[0].opts.body;
  assert.equal(body.from, SELF);
  assert.equal(body.library, true);
  assert.equal(body.data, true);
  assert.equal(body.image, false);
  // The run() toast names the copy, and nothing in the request touches the source phone.
  assert.match(String(a.requests[1].run ?? ''), /Copying Audiobookshelf to Den phone/);
  assert.equal(a.requests.length, 2);
});

test('copying over a phone that already has the module needs an explicit confirmation', () => {
  const a = openDialog('audiobookshelf', placementFor([app()], [app()])); // Den phone has it too
  const f = a.form.elements;
  // The To list offers it, marked "has it", and the confirmation row arms itself (data is checked).
  assert.match(a.form.elements.to._html, /value="q3f8d2c6e1a7">Den phone · has it/);
  assert.equal(f.replace.disabled, false);
  assert.equal(a.ok().disabled, true, 'Copy grey until the replacement is confirmed');
  f.replace.checked = true;
  f.replace.onchange(); // ticking the confirmation re-runs the gate
  assert.equal(a.ok().disabled, false);
  // Data unchecked: nothing is replaced, so the confirmation is not needed (and disarms).
  f.data.checked = false;
  f.data.onchange();
  assert.equal(f.replace.disabled, true);
  assert.equal(f.replace.checked, false);
  assert.equal(a.ok().disabled, false, 'the image is still picked: Copy pressable without confirmation');
  // A target without the module never arms the confirmation.
  const b = openDialog('audiobookshelf', placementFor([app()], [app({installed: false, enabled: false})]));
  assert.doesNotMatch(b.form.elements.to._html, /has it/);
  assert.equal(b.form.elements.replace.disabled, true);
  assert.equal(b.ok().disabled, false);
});

test('an app nobody has installed keeps the plain Install flow', () => {
  const a = openDialog('audiobookshelf', placementFor([app({installed: false, enabled: false})], [app({id: 'audiobookshelf', installed: false, enabled: false})]));
  const h = a.html();
  assert.match(h, /Install Audiobookshelf/);
  assert.doesNotMatch(h, /name="image"|name="data"|name="library"/);
  assert.equal(a.ok().disabled, false, 'a target phone exists: Install pressable');
  a.dlg.returnValue = 'ok';
  a.dlg.onclose();
  assert.equal(a.requests[0].route, 'modules/audiobookshelf/install');
});

test('every phrase the copy dialog shows has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of dialogCode.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  const ctx = vm.createContext({navigator: {language: 'en'}, localStorage: {getItem: () => null}, MutationObserver: class { observe() {} takeRecords() { return []; } }, Intl,
    document: {documentElement: {lang: 'en', dir: 'ltr'}, body: {nodeType: 1, matches: () => false, closest: () => null, getAttribute: () => null, childNodes: [], firstElementChild: null}, title: 'Homedroid'}});
  vm.runInContext(`${copySection}\nthis.rows = DASH_ROWS;`, ctx);
  const keys = new Set(ctx.rows.map(r => r[0]));
  for (const phrase of found) {
    assert.ok(keys.has(phrase), `missing catalogue row: ${phrase}`);
    const row = ctx.rows.find(r => r[0] === phrase);
    assert.equal(row.length, 4, phrase);
    for (const cell of row.slice(1)) assert.ok(cell && String(cell).trim(), `${phrase}: empty translation`);
  }
  // The placement hint the page shows statically is translated too.
  assert.ok(keys.has('Copy an app to another phone: pick what travels — its data, its container image, its library — and it installs and starts there. The copy leaves the old phone alone: stop or remove it there yourself.'));
});

// ---- the mock's copy semantics ----------------------------------------------------------------------

async function fixture(t) {
  const server = createMockServer({log() {}, delayMs: 1, jobStepMs: 1});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });
  const request = async (route, method = 'GET', body) => {
    const res = await fetch(base + '/api/' + route, {method, headers: {Authorization: 'Bearer demo', ...(body === undefined ? {} : {'Content-Type': 'application/json'})}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: res.status, data: await res.json()};
  };
  const waitFor = async ready => {
    const deadline = performance.now() + 5000;
    do {
      const {data} = await request('job');
      if (ready(data)) return data;
      await new Promise(r => setTimeout(r, 15));
    } while (performance.now() < deadline);
    assert.fail('job did not finish');
  };
  return {request, waitFor, state: server.state};
}

test('the mock copies the picked parts and never touches the source phone', async t => {
  const {request, waitFor, state} = await fixture(t);
  // Den phone gets Audiobookshelf too, so there is a source to copy from.
  const den = state.members[0];
  const denAbs = den.apps.find(a => a.def.id === 'audiobookshelf');
  denAbs.installed = denAbs.enabled = true;
  const modules = (await request('modules')).data.apps;
  assert.equal(modules.find(a => a.id === 'audiobookshelf').hasImages, true);
  assert.equal(modules.find(a => a.id === 'jellyfin').hasImages, false);

  const r = await request(`modules/audiobookshelf/copy`, 'POST', {from: den.id, data: true, image: false, library: false});
  assert.equal(r.status, 200);
  await waitFor(j => !j.running);
  const self = (await request('modules')).data.apps.find(a => a.id === 'audiobookshelf');
  assert.equal(self.installed, true);
  assert.equal(self.enabled, true);
  // The source keeps running: a copy leaves it alone.
  assert.equal(den.apps.find(a => a.def.id === 'audiobookshelf').enabled, true);
  assert.equal(den.apps.find(a => a.def.id === 'audiobookshelf').installed, true);

  // Nothing picked: refused, exactly like the greyed button on the dashboard.
  const none = await request(`modules/audiobookshelf/copy`, 'POST', {from: den.id, data: false, image: false});
  assert.equal(none.status, 400);
  assert.match(none.data.error, /Choose what to copy/);
  // An apk module cannot copy an image it does not have (self runs mosquitto, den does not).
  const apk = await request(`modules/mosquitto/copy`, 'POST', {from: state.self.id, data: false, image: true});
  assert.equal(apk.status, 400);
});

test('the mock copies over an install the target already has', async t => {
  const {request, waitFor, state} = await fixture(t);
  // Both phones have Audiobookshelf: the copy replaces the target's data; the source keeps running.
  const selfAbs = state.self.apps.find(a => a.def.id === 'audiobookshelf');
  selfAbs.installed = selfAbs.enabled = true;
  const denAbs = state.members[0].apps.find(a => a.def.id === 'audiobookshelf');
  denAbs.installed = denAbs.enabled = true;
  const r = await request(`modules/audiobookshelf/copy`, 'POST', {from: state.members[0].id, data: true, image: false, library: false});
  assert.equal(r.status, 200);
  await waitFor(j => !j.running);
  assert.equal(selfAbs.installed, true);
  assert.equal(selfAbs.enabled, true);
  assert.equal(denAbs.enabled, true, 'the source keeps running: a copy leaves it alone');
});