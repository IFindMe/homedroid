'use strict';
// The Shared data page and /api/sync (docs/design/sync.md): the nav wiring, the copy in all four
// languages, the render states against the strict stand-in DOM, and the mock's registry
// simulation — shared-out claiming, shared-in available-offline, the conflict, and the source
// rules. The phone side (SyncCore/Sync/SyncEngineCore) has its own JVM tests.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const {strictNodes, staticIds} = require('./standin-dom.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const pageCode = slice('// ---- Shared data (cluster sharing)', '// ---- End shared data');
const esc = s => String(s ?? '').replace(/[&<>"']/g, ch => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[ch]));
const DEN = 'q3f8d2c6e1a7', GARAGE = 'r9b4a7e3c2f5';

async function fixture(t) {
  const server = createMockServer({log() {}, delayMs: 1, jobStepMs: 1});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });
  const request = async (route, method = 'GET', body) => {
    const res = await fetch(base + '/api/' + route, {method, headers: {Authorization: 'Bearer demo', ...(body === undefined ? {} : {'Content-Type': 'application/json'})}, body: body === undefined ? undefined : JSON.stringify(body)});
    return {status: res.status, data: await res.json()};
  };
  return {request, state: server.state};
}

// ---- wiring and copy ----------------------------------------------------------------------------

test('the Shared data page is wired into the dashboard', () => {
  assert.ok(pageCode.length > 1000);
  // The nav entry lives in the Files & Data group, right after Files; the old Sync entry is gone.
  assert.match(html, /<a title="Shared data" href="#shared-data" data-tab="shared-data">/);
  assert.match(html, /<section data-view="shared-data" class="hidden">/);
  assert.doesNotMatch(html, /data-tab="sync"/);
  assert.doesNotMatch(html, /href="#sync"/);
  assert.doesNotMatch(html, /renderSync|syncSourceHtml|syToggle/);
  for (const id of ['shHead', 'shEngine', 'shOut', 'shIn']) assert.ok(html.includes(`id="${id}"`), id);
  for (const act of ['shShare', 'shOffline', 'shResolve']) assert.match(pageCode, new RegExp(`data-act="${act}"`));
  assert.ok(html.includes("registerPage('shared-data', renderShared, 10000);"));
  const dataGroup = html.indexOf('data-group="data"');
  assert.ok(dataGroup > 0);
  assert.ok(html.indexOf('data-tab="files"', dataGroup) < html.indexOf('data-tab="shared-data"', dataGroup));
  assert.ok(html.indexOf('data-tab="shared-data"', dataGroup) < html.indexOf('data-group="network"', dataGroup));
  // The direct link mirrors the nav entry, and the activity allowlist knows the page, so the
  // phone's own link to it does not silently fall back to the dashboard.
  const direct = fs.readFileSync('app/src/main/java/dev/homedroid/DirectLinksCore.kt', 'utf8');
  assert.match(direct, /"export-import", "shared-data"/);
  const activity = fs.readFileSync('app/src/main/java/dev/homedroid/DashboardActivity.kt', 'utf8');
  assert.match(activity.match(/private val pages = setOf\(([^)]*)\)/)[1], /"shared-data"/);
});

test('every phrase the Shared data page shows has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of pageCode.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  // Static markup: the title and its blurb, and the engine-state words the chip translates.
  // "Syncthing" and module names are product names and stay untranslated where they appear.
  for (const s of [
    'Shared data',
    'Share a module’s data with the other phones, or keep an offline copy of a module another phone owns. The module itself runs only on its owner.',
    'running', 'starting', 'stopped', 'not started',
  ]) add(s);
  const ctx = vm.createContext({navigator: {language: 'en'}, localStorage: {getItem: () => null}, MutationObserver: class { observe() {} takeRecords() { return []; } }, Intl,
    document: {documentElement: {lang: 'en', dir: 'ltr'}, body: {nodeType: 1, matches: () => false, closest: () => null, getAttribute: () => null, childNodes: [], firstElementChild: null}, title: 'Homedroid'}});
  vm.runInContext(`${copySection}\nthis.rows = DASH_ROWS;`, ctx);
  const keys = new Set(ctx.rows.map(r => r[0]));
  for (const phrase of found) {
    assert.ok(keys.has(phrase), `missing catalogue row: ${phrase}`);
    const row = ctx.rows.find(r => r[0] === phrase);
    assert.equal(row.length, 4, phrase); // English + pt-BR + ar + ru
    for (const cell of row.slice(1)) assert.ok(cell && String(cell).trim(), `${phrase}: empty translation`);
  }
});

// ---- the render states ----------------------------------------------------------------------------

/** Runs the page slice against the strict stand-in DOM with one /api/sync payload; returns the DOM. */
async function draw(s) {
  const dom = strictNodes(staticIds(html));
  const ctx = vm.createContext({
    $: dom.$,
    setHTML: (el, h) => { if (el._html === h) return false; el._html = h; el.innerHTML = h; return true; },
    // The real t(): English fallback with %N substitution (no catalogue in a bare vm).
    t: (x, ...args) => String(x).replace(/%(\d)/g, (m, i) => args[i - 1] ?? m), esc,
    icon: name => `<svg class="i"><use href="#i-${name}"/></svg>`,
    bytes: n => `${n} B`,
    notice: (kind, text, extra = '') => `<div class="notice ${kind}">${text}${extra}</div>`,
    api: async () => s,
    registerPage: () => {}, ACT: {},
  });
  vm.runInContext(`${pageCode}\nthis.render = renderShared;`, ctx);
  await ctx.render();
  return dom;
}

const SELF = 'p7c1e0a2b9d4';
const paired = (modules, self = SELF) => ({
  engine: {state: 'running', version: 'v2.2.0'},
  cluster: {paired: true, self, members: [{id: DEN, name: 'Den phone'}, {id: GARAGE, name: 'Garage cam'}]},
  modules,
});
// The API's per-module shape (Sync.syncStatus): ownerId routes the section, the switches are its state.
const outMod = (over = {}) => ({id: 'jellyfin', name: 'Jellyfin', size: 5, syncEnabled: false, role: 'none',
  ownerId: null, ownerName: null, sharing: false, availableOffline: false, source: null, ...over});
const inMod = (over = {}) => ({id: 'vaultwarden', name: 'Vaultwarden', size: 9, syncEnabled: false, role: 'none',
  ownerId: DEN, ownerName: 'Den phone', sharing: false, availableOffline: false, source: DEN, ...over});

test('an unpaired phone is pointed at the Cluster page', async () => {
  const dom = await draw({engine: {state: 'off', version: null}, cluster: {paired: false, self: SELF, members: []}, modules: []});
  assert.match(dom.nodes['#shHead'].innerHTML, /Pair phones in Cluster to share data/);
  assert.match(dom.nodes['#shHead'].innerHTML, /href="#cluster"[^>]*>.*Open Cluster/);
  assert.equal(dom.nodes['#shEngine'].innerHTML, '');
  assert.equal(dom.nodes['#shOut'].innerHTML, '');
  assert.equal(dom.nodes['#shIn'].innerHTML, '');
});

test('shared out lists this phone’s modules with the share switch', async () => {
  const dom = await draw(paired([
    outMod({syncEnabled: true, role: 'owner', sharing: true, replicas: [{phone: 'Den phone', completion: 100}, {phone: 'Garage cam', completion: null}]}),
    outMod({id: 'frigate', name: 'Frigate', size: null}),
  ]));
  const h = dom.nodes['#shOut'].innerHTML;
  assert.match(h, /Shared out/);
  assert.match(h, /Jellyfin/);
  assert.match(h, /5 B/);
  assert.match(h, /aria-checked="true"[^>]*data-act="shShare"[^>]*data-id="jellyfin"/);
  assert.match(h, /Den phone · 100% complete/);
  assert.match(h, /Garage cam(?! ·)/); // the offline member has no completion, never a fake 100
  // An unshared module: the switch is off, and no replica list before it shares.
  assert.match(h, /Frigate/);
  assert.match(h, /Measuring…/);
  assert.match(h, /aria-checked="false"[^>]*data-act="shShare"[^>]*data-enabled="1"/);
  assert.equal((h.match(/Replicas appear/g) || []).length, 0);
  // No shared-in modules: the section shows its empty state, never a fake list.
  assert.match(dom.nodes['#shIn'].innerHTML, /Nothing shared in yet/);
});

test('a shared-out owner with no connected replicas says so', async () => {
  const dom = await draw(paired([outMod({syncEnabled: true, role: 'owner', sharing: true, replicas: []})]));
  assert.match(dom.nodes['#shOut'].innerHTML, /Replicas appear once the other phones connect\./);
});

test('shared in lists foreign-owned modules with the available-offline switch', async () => {
  const dom = await draw(paired([
    inMod(),
    inMod({id: 'adguard', name: 'AdGuard Home', size: 7, syncEnabled: true, role: 'replica',
      availableOffline: true, seeding: {pct: 45}}),
  ]));
  const h = dom.nodes['#shIn'].innerHTML;
  assert.match(h, /Shared in/);
  assert.match(h, /Vaultwarden/);
  assert.match(h, /Owned by Den phone/);
  assert.match(h, /aria-checked="false"[^>]*data-act="shOffline"[^>]*data-id="vaultwarden"[^>]*data-owner="q3f8d2c6e1a7"/);
  assert.match(h, /Switch on Available offline to keep an up-to-date read-only copy/);
  // The switch on: seeding progress and the read-only rule; the module never runs here.
  assert.match(h, /AdGuard Home/);
  assert.match(h, /aria-checked="true"[^>]*data-act="shOffline"[^>]*data-id="adguard"/);
  assert.match(h, /Seeding 45%/);
  assert.match(h, /<progress max="100" value="45"/);
  assert.match(h, /Read-only: edits on this copy are overwritten by the owner\./);
  // A shared-in module is never in the shared-out list.
  assert.doesNotMatch(dom.nodes['#shOut'].innerHTML, /Vaultwarden|AdGuard/);
});

test('a shared-in module this phone lacks shows greyed out with the reason', async () => {
  const dom = await draw(paired([
    // Sync.syncStatus lists foreign-owned catalog modules even when this phone lacks them:
    // installed:false, no size, no switches — the row explains instead of vanishing.
    inMod({id: 'wgeasy', name: 'WireGuard (wg-easy)', size: null, installed: false, source: null}),
  ]));
  const h = dom.nodes['#shIn'].innerHTML;
  assert.match(h, /WireGuard \(wg-easy\)/);
  assert.match(h, /Owned by Den phone/);
  assert.match(h, /Not installed here/);
  // The available-offline switch is visible but disabled — no action is possible without an install.
  assert.match(h, /data-act="shOffline"[^>]*data-id="wgeasy"[^>]*disabled/);
  assert.match(h, /doesn’t have the module installed yet/);
  // A missing module never claims a size ("Measuring…" is for installed ones still being measured).
  assert.doesNotMatch(h, /Measuring…/);
  // It is a shared-in row only, never in shared out.
  assert.match(dom.nodes['#shOut'].innerHTML, /Nothing shared out yet/);
});

test('the owner’s replica chip greys a member that lacks the module', async () => {
  const dom = await draw(paired([
    outMod({syncEnabled: true, role: 'owner', sharing: true, replicas: [
      {phone: 'Den phone', completion: 100, installed: true},
      {phone: 'Garage cam', completion: null, installed: false},
    ]}),
  ]));
  const h = dom.nodes['#shOut'].innerHTML;
  assert.match(h, /Den phone · 100% complete/);
  // The member without the module gets a dimmed chip and the honest reason — never a fake completion.
  assert.match(h, /class="chip dim"/);
  assert.match(h, /Garage cam · not installed/);
  assert.doesNotMatch(h, /Garage cam · \d+%/);
});

test('a conflict offers the keeper choice, never a magic winner', async () => {
  const dom = await draw(paired([outMod({id: 'adguard', name: 'AdGuard Home', size: 7, role: 'conflict'})]));
  const h = dom.nodes['#shOut'].innerHTML;
  assert.match(h, /This module is enabled on more than one phone and no phone owns it yet\./);
  assert.match(h, /Choose which phone keeps it:/);
  assert.match(h, /data-act="shResolve"[^>]*data-id="adguard"[^>]*data-owner="p7c1e0a2b9d4"[^>]*>Keep on this phone/);
  assert.match(h, new RegExp(`data-act="shResolve"[^>]*data-owner="${DEN}"[^>]*>Den phone`));
  assert.match(h, /data-act="shResolve"[^>]*data-owner="r9b4a7e3c2f5"[^>]*>Garage cam/);
});

test('empty states: install first, and nothing shared either way', async () => {
  const none = await draw(paired([]));
  assert.match(none.nodes['#shOut'].innerHTML, /Install a module first — Shared data shares the data of installed modules\./);
  const onlyIn = await draw(paired([inMod()]));
  assert.match(onlyIn.nodes['#shOut'].innerHTML, /Nothing shared out yet/);
  assert.doesNotMatch(onlyIn.nodes['#shOut'].innerHTML, /Install a module first/);
});

// ---- the mock registry simulation -------------------------------------------------------------------

test('sharing a module claims it and renders it as shared out', async t => {
  const {request, state} = await fixture(t);
  const before = await request('sync');
  assert.equal(before.data.engine.state, 'off');
  const r = await request('sync/enable', 'POST', {module: 'jellyfin', enabled: true});
  assert.equal(r.status, 200);
  const st = await request('sync');
  const jellyfin = st.data.modules.find(m => m.id === 'jellyfin');
  assert.equal(jellyfin.role, 'owner');
  assert.equal(jellyfin.ownerId, SELF);
  assert.equal(jellyfin.sharing, true);
  assert.equal(jellyfin.availableOffline, false);
  assert.equal(st.data.engine.state, 'running');
  assert.equal(state.self.sync.owners.jellyfin, SELF); // enabling claims — it never steals
  // The page renders the claim under Shared out.
  const dom = await draw(st.data);
  assert.match(dom.nodes['#shOut'].innerHTML, /Jellyfin/);
  assert.match(dom.nodes['#shOut'].innerHTML, /aria-checked="true"[^>]*data-act="shShare"/);
});

test('a foreign-owned module stays out of shared out until the offline switch claims a copy', async t => {
  const {request, state} = await fixture(t);
  // Den phone owns adguard; this phone has it installed but must not run a two-way merge over it.
  state.self.sync = {selected: new Set(), startedOnce: false, owners: {adguard: DEN}, sources: {}};
  const plain = await request('sync');
  const m = plain.data.modules.find(x => x.id === 'adguard');
  assert.equal(m.ownerId, DEN);
  assert.equal(m.ownerName, 'Den phone');
  assert.equal(m.role, 'none'); // standalone on local data until the user opts in
  assert.equal(m.sharing, false);
  assert.equal(m.availableOffline, false);
  // Without the switch the module never appears in shared out.
  let dom = await draw(plain.data);
  assert.doesNotMatch(dom.nodes['#shOut'].innerHTML, /AdGuard/);
  assert.match(dom.nodes['#shIn'].innerHTML, /AdGuard Home/);
  // Available offline on: the copy follows the owner.
  const r = await request('sync/enable', 'POST', {module: 'adguard', enabled: true, source: DEN});
  assert.equal(r.status, 200);
  const on = await request('sync');
  const m2 = on.data.modules.find(x => x.id === 'adguard');
  assert.equal(m2.role, 'replica');
  assert.equal(m2.availableOffline, true);
  assert.equal(m2.sharing, false);
  assert.equal(state.self.sync.sources.adguard, DEN);
  dom = await draw(on.data);
  assert.match(dom.nodes['#shIn'].innerHTML, /aria-checked="true"[^>]*data-act="shOffline"[^>]*data-id="adguard"/);
  // Switching it off returns the module to local data.
  const off = await request('sync/enable', 'POST', {module: 'adguard', enabled: false});
  assert.equal(off.status, 200);
  assert.equal(state.self.sync.sources.adguard, '');
  const m3 = (await request('sync')).data.modules.find(x => x.id === 'adguard');
  assert.equal(m3.availableOffline, false);
  assert.equal(m3.role, 'none');
});

test('a shared module this phone lacks appears greyed in shared in and cannot be enabled here', async t => {
  const {request, state} = await fixture(t);
  // Den phone owns wgeasy; this phone never installed it — the registry share must still show here.
  state.self.sync = {selected: new Set(), startedOnce: false, owners: {wgeasy: DEN}, sources: {}};
  const st = await request('sync');
  const m = st.data.modules.find(x => x.id === 'wgeasy');
  assert.equal(m.installed, false);
  assert.equal(m.ownerId, DEN);
  assert.equal(m.ownerName, 'Den phone');
  assert.equal(m.sharing, false);
  assert.equal(m.availableOffline, false);
  // Installed entries say so explicitly (the page only greys installed === false).
  assert.equal(st.data.modules.find(x => x.id === 'jellyfin').installed, true);
  // Turning Available offline on for a module this phone lacks is refused, like the real API.
  const bad = await request('sync/enable', 'POST', {module: 'wgeasy', enabled: true, source: DEN});
  assert.equal(bad.status, 400);
  assert.match(bad.data.error || '', /wgeasy is not installed on this phone/);
  // The page renders it in Shared in, greyed with the reason.
  const dom = await draw(st.data);
  assert.match(dom.nodes['#shIn'].innerHTML, /WireGuard \(wg-easy\)/);
  assert.match(dom.nodes['#shIn'].innerHTML, /Not installed here/);
  assert.match(dom.nodes['#shIn'].innerHTML, /data-act="shOffline"[^>]*data-id="wgeasy"[^>]*disabled/);
});

test('shared-out replica chips mark members that lack the module', async t => {
  const {request} = await fixture(t);
  await request('sync/enable', 'POST', {module: 'jellyfin', enabled: true});
  const st = await request('sync');
  const m = st.data.modules.find(x => x.id === 'jellyfin');
  // Both members only have adguard installed: neither can receive jellyfin's data, so neither
  // chip claims a completion.
  assert.deepEqual(m.replicas.map(r => r.installed), [false, false]);
  const dom = await draw(st.data);
  assert.match(dom.nodes['#shOut'].innerHTML, /Den phone · not installed/);
  assert.match(dom.nodes['#shOut'].innerHTML, /Garage cam · not installed/);
});

test('a standby source must be the phone that owns the module', async t => {
  const {request, state} = await fixture(t);
  state.self.sync = {selected: new Set(), startedOnce: false, owners: {adguard: DEN}, sources: {}};
  const bad = await request('sync/enable', 'POST', {module: 'adguard', enabled: true, source: GARAGE});
  assert.equal(bad.status, 400);
  assert.match(bad.data.error || '', /Only the phone that owns AdGuard Home/);
  const selfSource = await request('sync/enable', 'POST', {module: 'adguard', enabled: true, source: SELF});
  assert.equal(selfSource.status, 400); // your own id is not a foreign standby source
});

test('a conflict resolves to a chosen keeper, never a magic winner', async t => {
  const {request, state} = await fixture(t);
  // adguard is installed and enabled on this phone and both members: a conflict until claimed.
  const first = await request('sync');
  assert.equal(first.data.modules.find(m => m.id === 'adguard').role, 'conflict');
  let dom = await draw(first.data);
  assert.match(dom.nodes['#shOut'].innerHTML, /Choose which phone keeps it:/);
  const bad = await request('sync/resolve', 'POST', {module: 'adguard', owner: 'no-such-phone'});
  assert.equal(bad.status, 400);
  const r = await request('sync/resolve', 'POST', {module: 'adguard', owner: DEN});
  assert.equal(r.status, 200);
  assert.equal(state.self.sync.owners.adguard, DEN);
  const after = await request('sync');
  assert.equal(after.data.modules.find(m => m.id === 'adguard').role, 'none'); // shared-in, no copy yet
});

test('takeover and take-back respect the registry', async t => {
  const {request, state} = await fixture(t);
  state.self.sync = {selected: new Set(), startedOnce: false, owners: {adguard: DEN}, sources: {}};
  const taken = await request('sync/takeover', 'POST', {module: 'adguard'});
  assert.equal(taken.status, 200);
  assert.equal(state.self.sync.owners.adguard, SELF);
  const again = await request('sync/takeover', 'POST', {module: 'adguard'});
  assert.equal(again.status, 400); // already ours
  const back = await request('sync/takeback', 'POST', {module: 'adguard'});
  assert.equal(back.status, 400);
});

test('the storage endpoint still reports the cluster view and validates the source', async t => {
  const {request, state} = await fixture(t);
  const before = await request('modules/jellyfin/storage');
  assert.equal(before.status, 200);
  assert.equal(before.data.cluster, null, 'no standby copy while nobody owns the module elsewhere');
  state.self.syncViews = {jellyfin: {role: 'replica', owner: 'Den phone', ownerId: 'q3f8d2c6e1a7'}};
  const after = await request('modules/jellyfin/storage');
  assert.deepEqual(after.data.cluster, {owner: 'q3f8d2c6e1a7', ownerName: 'Den phone', exists: true, size: 123_456_789});
  // The Shared data page no longer posts a source from the storage dialog, but the API still
  // validates it: "" clears the standby, the owner id selects it, anything else fails.
  state.self.sync = {selected: new Set(), startedOnce: false, owners: {jellyfin: DEN}, sources: {}};
  assert.equal((await request('modules/jellyfin/storage', 'POST', {volume: -1, source: ''})).status, 200);
  assert.equal((await request('modules/jellyfin/storage', 'POST', {volume: -1, source: DEN})).status, 200);
  assert.equal((await request('modules/jellyfin/storage', 'POST', {volume: -1, source: 'zzzz'})).status, 400);
});

test('the mock refuses unknown modules and unknown keepers', async t => {
  const {request} = await fixture(t);
  assert.equal((await request('sync/enable', 'POST', {module: 'no-such-app', enabled: true})).status, 400);
  assert.equal((await request('sync/enable', 'POST', {module: 'jellyfin', enabled: true})).status, 200);
  assert.equal((await request('sync/resolve', 'POST', {module: 'no-such-app', owner: DEN})).status, 400);
  assert.equal((await request('sync/resolve', 'POST', {module: 'jellyfin', owner: ''})).status, 400);
});
