'use strict';
// The Sync page and /api/sync (docs/design/sync.md): the nav wiring, the copy in all four
// languages, the render states against the strict stand-in DOM, and the mock's registry
// simulation — the natural adguard conflict, claims on enable, resolve, takeover and the
// take-back refusal. The phone side (SyncCore/Sync/SyncEngineCore) has its own JVM tests.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const {strictNodes, staticIds} = require('./standin-dom.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const pageCode = slice('// ---- Sync (cluster replication)', '// ---- End sync');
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

test('the Sync page is wired into the dashboard', () => {
  assert.ok(pageCode.length > 1000);
  assert.match(html, /<a title="Sync" href="#sync" data-tab="sync">/);
  assert.match(html, /<section data-view="sync" class="hidden">/);
  for (const id of ['syHead', 'syEngine', 'syModules']) assert.ok(html.includes(`id="${id}"`), id);
  for (const act of ['syToggle', 'syResolve']) assert.match(pageCode, new RegExp(`data-act="${act}"`));
  // The ownership moves left the Sync page for the module card's storage dialog (Cluster section).
  assert.doesNotMatch(pageCode, /data-act="syTakeover"|data-act="syTakeback"/);
  for (const act of ['syncRunHere', 'syncOwnBack']) assert.match(html, new RegExp(`data-act="${act}"`));
  assert.ok(html.includes("registerPage('sync', renderSync, 10000);"));
  // The entry sits in the System group, after Import & Export.
  const nav = html.indexOf('data-group="system"');
  assert.ok(nav > 0);
  assert.ok(html.indexOf('data-tab="export-import"', nav) < html.indexOf('data-tab="sync"', nav));
  assert.ok(html.indexOf('data-tab="sync"', nav) < html.indexOf('</nav>', nav), 'the entry is inside the nav');
  // The direct link mirrors the nav entry, and the activity allowlist knows the Sync page, so the
  // phone's own link to it does not silently fall back to the dashboard.
  const direct = fs.readFileSync('app/src/main/java/dev/homedroid/DirectLinksCore.kt', 'utf8');
  assert.match(direct, /"export-import", "sync"/);
  const activity = fs.readFileSync('app/src/main/java/dev/homedroid/DashboardActivity.kt', 'utf8');
  assert.match(activity.match(/private val pages = setOf\(([^)]*)\)/)[1], /"sync"/);
});

test('every phrase the Sync page shows has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of pageCode.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  // Static markup: the heading and its blurb, and the engine-state words the chip translates.
  // "Sync", "Syncthing" and module names are product names and stay untranslated where they appear.
  for (const s of [
    'Sync',
    'Replicate a module’s data to every phone in the cluster. The module runs on one phone, the owner; the others keep a read-only copy and can take over if the owner goes away.',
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
  vm.runInContext(`${pageCode}\nthis.render = renderSync;`, ctx);
  await ctx.render();
  return dom;
}

const paired = (modules, self = 'p7c1e0a2b9d4') => ({
  engine: {state: 'running', version: 'v2.2.0'},
  cluster: {paired: true, self, members: [{id: DEN, name: 'Den phone'}, {id: GARAGE, name: 'Garage cam'}]},
  modules,
});

test('an unpaired phone is pointed at the Cluster page', async () => {
  const dom = await draw({engine: {state: 'off', version: null}, cluster: {paired: false, self: 'p7c1e0a2b9d4', members: []}, modules: []});
  assert.match(dom.nodes['#syHead'].innerHTML, /Pair phones in Cluster to use Sync/);
  assert.match(dom.nodes['#syHead'].innerHTML, /href="#cluster"[^>]*>.*Open Cluster/);
  assert.equal(dom.nodes['#syEngine'].innerHTML, '');
  assert.equal(dom.nodes['#syModules'].innerHTML, '');
});

test('an owner sees its replicas and their freshness', async () => {
  const dom = await draw(paired([
    {id: 'jellyfin', name: 'Jellyfin', size: 123_456_789, syncEnabled: true, role: 'owner',
      replicas: [{phone: 'Den phone', completion: 100}, {phone: 'Garage cam', completion: null}]},
  ]));
  const h = dom.nodes['#syModules'].innerHTML;
  assert.match(h, /Jellyfin/);
  assert.match(h, />Owner</);
  assert.match(h, /123456789 B/);
  assert.match(h, /Den phone · 100% complete/);
  assert.match(h, /Garage cam(?! ·)/); // the offline member has no completion, never a fake 100
  assert.doesNotMatch(h, /Replicas appear/);
  assert.match(h, /aria-checked="true"[^>]*data-act="syToggle"/);
});

test('an owner with no connected replicas says so', async () => {
  const dom = await draw(paired([
    {id: 'jellyfin', name: 'Jellyfin', size: 5, syncEnabled: true, role: 'owner', replicas: []},
  ]));
  assert.match(dom.nodes['#syModules'].innerHTML, /Replicas appear once the other phones connect\./);
});

test('a replica shows its owner, the read-only rule and seeding, but hosts no ownership moves', async () => {
  const dom = await draw(paired([
    {id: 'vaultwarden', name: 'Vaultwarden', size: 9, syncEnabled: true, role: 'replica', owner: 'Den phone', seeding: {pct: 45}},
  ]));
  const h = dom.nodes['#syModules'].innerHTML;
  assert.match(h, /Owned by Den phone/);
  assert.match(h, /Read-only: edits on this copy are overwritten by the owner\./);
  assert.match(h, /Seeding 45%/);
  assert.match(h, /<progress max="100" value="45"/);
  assert.match(h, />Replica</);
  // The moves live on the module card's storage dialog now (see the syncClusterHtml test).
  assert.doesNotMatch(h, /data-act="syTakeover"|data-act="syTakeback"/);
});

test('a conflict offers the keeper choice, never a magic winner', async () => {
  const dom = await draw(paired([
    // Conflicts surface even while sync is off for the module: it is about the one-instance rule.
    {id: 'adguard', name: 'AdGuard Home', size: 7, syncEnabled: false, role: 'conflict'},
  ]));
  const h = dom.nodes['#syModules'].innerHTML;
  assert.match(h, /This module is enabled on more than one phone and no phone owns it yet\./);
  assert.match(h, /Choose which phone keeps it:/);
  assert.match(h, /data-act="syResolve"[^>]*data-id="adguard"[^>]*data-owner="p7c1e0a2b9d4"[^>]*>Keep on this phone/);
  assert.match(h, new RegExp(`data-act="syResolve"[^>]*data-owner="${DEN}"[^>]*>Den phone`));
  assert.match(h, /data-act="syResolve"[^>]*data-owner="r9b4a7e3c2f5"[^>]*>Garage cam/);
  assert.match(h, />Conflict</);
  assert.match(h, /aria-checked="false"[^>]*data-act="syToggle"[^>]*data-enabled="1"/);
});

test('a module nobody selected shows no role and an off toggle', async () => {
  const dom = await draw(paired([
    {id: 'frigate', name: 'Frigate', size: null, syncEnabled: false, role: 'none'},
  ]));
  const h = dom.nodes['#syModules'].innerHTML;
  assert.match(h, /Frigate/);
  assert.match(h, /Measuring…/); // the size cache has not filled yet
  assert.match(h, /aria-checked="false"[^>]*data-act="syToggle"[^>]*data-enabled="1"/);
  assert.doesNotMatch(h, />Owner</);
  assert.doesNotMatch(h, />Replica</);
});

test('a phone with no installed modules is told to install one first', async () => {
  const dom = await draw(paired([]));
  assert.match(dom.nodes['#syModules'].innerHTML, /Install a module first — Sync replicates the data of installed modules\./);
});

// ---- the mock's registry simulation -----------------------------------------------------------------

test('the mock starts with nothing selected and adguard as a natural conflict', async (t) => {
  const {request} = await fixture(t);
  const {status: code, data: s} = await request('sync');
  assert.equal(code, 200);
  assert.equal(s.engine.state, 'off');
  assert.equal(s.cluster.paired, true);
  assert.deepEqual(s.cluster.members.map(m => m.name), ['Den phone', 'Garage cam']);
  const adguard = s.modules.find(m => m.id === 'adguard');
  assert.equal(adguard.role, 'conflict', 'installed+enabled on three phones, nobody owns it');
  assert.equal(s.modules.find(m => m.id === 'jellyfin').role, 'none');
  assert.ok(s.modules.find(m => m.id === 'jellyfin').size > 0);
});

test('enabling selects and claims; the owner sees its replicas', async (t) => {
  const {request} = await fixture(t);
  assert.equal((await request('sync/enable', 'POST', {module: 'jellyfin', enabled: true})).status, 200);
  const s = (await request('sync')).data;
  assert.equal(s.engine.state, 'running');
  assert.equal(s.engine.version, 'v2.2.0');
  const jf = s.modules.find(m => m.id === 'jellyfin');
  assert.equal(jf.syncEnabled, true);
  assert.equal(jf.role, 'owner', 'enabling an unclaimed module claims it here');
  assert.deepEqual(jf.replicas, [{phone: 'Den phone', completion: 100}, {phone: 'Garage cam', completion: null}]);
  // Turning it off again leaves the claim behind, like the real registry (only a takeover moves it).
  await request('sync/enable', 'POST', {module: 'jellyfin', enabled: false});
  const after = (await request('sync')).data.modules.find(m => m.id === 'jellyfin');
  assert.equal(after.role, 'none');
  assert.equal((await request('sync')).data.engine.state, 'stopped');
});

test('resolve gives the conflict to a member, which then sees a replica', async (t) => {
  const {request} = await fixture(t);
  assert.equal((await request('sync/resolve', 'POST', {module: 'adguard', owner: DEN})).status, 200);
  assert.equal((await request('sync/enable', 'POST', {module: 'adguard', enabled: true})).status, 200);
  const ag = (await request('sync')).data.modules.find(m => m.id === 'adguard');
  assert.equal(ag.role, 'replica');
  assert.equal(ag.owner, 'Den phone');
  assert.ok(ag.seeding && ag.seeding.pct >= 0 && ag.seeding.pct <= 100);
  // Enabling never steals: the claim stays with Den.
  assert.equal((await request('sync/resolve', 'POST', {module: 'adguard', owner: 'p7c1e0a2b9d4'})).status, 200);
});

test('takeover claims the module; take-back refuses when already the owner', async (t) => {
  const {request} = await fixture(t);
  await request('sync/resolve', 'POST', {module: 'adguard', owner: DEN});
  await request('sync/enable', 'POST', {module: 'adguard', enabled: true});
  assert.equal((await request('sync/takeover', 'POST', {module: 'adguard'})).status, 200);
  assert.equal((await request('sync')).data.modules.find(m => m.id === 'adguard').role, 'owner');
  const tb = await request('sync/takeback', 'POST', {module: 'adguard'});
  assert.equal(tb.status, 400);
});

test('the mock refuses unknown modules and unknown keepers', async (t) => {
  const {request} = await fixture(t);
  assert.equal((await request('sync/enable', 'POST', {module: 'nope', enabled: true})).status, 400);
  assert.equal((await request('sync/resolve', 'POST', {module: 'adguard', owner: 'zzzz'})).status, 400);
  assert.equal((await request('sync/resolve', 'POST', {module: 'adguard'})).status, 400);
});

// ---- the ownership moves live on the module card's storage dialog ------------------------------

test("the storage dialog's Cluster section shows the role and only the moves this phone can make", () => {
  const code = slice('function syncClusterHtml', '\nconst ACT = {');
  const ctx = vm.createContext({esc, t: (x, ...args) => String(x).replace(/%(\d)/g, (m, i) => args[i - 1] ?? m), icon: () => ''});
  vm.runInContext(code, ctx);
  const render = vm.runInContext('syncClusterHtml', ctx);
  const x = {id: 'vaultwarden'};
  const unshared = render({sync: null}, x);
  assert.match(unshared, /Not shared with the cluster yet/);
  assert.doesNotMatch(unshared, /data-act=/);
  const owner = render({sync: {role: 'owner'}}, x);
  assert.match(owner, /Runs on this phone; the other phones keep read-only replicas\./);
  assert.doesNotMatch(owner, /data-act=/);
  const replica = render({sync: {role: 'replica', owner: 'Den phone'}}, x);
  assert.match(replica, /Owned by Den phone/);
  assert.match(replica, /data-act="syncRunHere"[^>]*data-id="vaultwarden"/);
  assert.match(replica, /data-act="syncOwnBack"[^>]*data-id="vaultwarden"/);
  const remote = render({sync: {role: 'remote', owner: 'Den phone'}}, x);
  assert.match(remote, /Runs on Den phone\. Sync is off on this phone, so it has no local copy\./);
  assert.match(remote, /data-act="syncRunHere"/);
  assert.doesNotMatch(remote, /data-act="syncOwnBack"/);
  const conflict = render({sync: {role: 'conflict'}}, x);
  assert.match(conflict, /Two phones claim ownership\. Resolve the conflict on the Sync page\./);
  assert.doesNotMatch(conflict, /data-act=/);
});

test('the storage endpoint reports the cluster view, and null while the module is unshared', async (t) => {
  const {request, state} = await fixture(t);
  const before = await request('modules/jellyfin/storage');
  assert.equal(before.status, 200);
  assert.equal(before.data.sync, null);
  state.self.syncViews = {jellyfin: {role: 'replica', owner: 'Den phone'}};
  const after = await request('modules/jellyfin/storage');
  assert.equal(after.data.sync.role, 'replica');
  assert.equal(after.data.sync.owner, 'Den phone');
});