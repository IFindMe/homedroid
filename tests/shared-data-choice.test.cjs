'use strict';
// The storage dialog's Shared data category (docs/design/sync.md failover): a foreign-owned
// module gets a third option group — "Shared data from <phone>" — which points the module at the
// owner's synced copy and runs it here while the owner is gone or not running it. The category
// appears only for a shared-in match; the Change button also serves modules with no library of
// their own; and the mock's /api/modules/<id>/storage mirrors the shared option's semantics.
// The phone side (SyncCore.failoverRun, heartbeat) has its own JVM tests.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const esc = s => String(s ?? '').replace(/[&<>"']/g, ch => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[ch]));
const DEN = 'q3f8d2c6e1a7', SELF = 'p7c1e0a2b9d4';

// ---- the dialog render ----------------------------------------------------------------------------

/** Runs ACT.modStorage against a stand-in page; returns the captured formDialog options and API calls. */
async function openStorage(storage, app = {}) {
  let dlg = null;
  const calls = [];
  const ctx = vm.createContext({
    esc,
    bytes: n => `${n} B`,
    notice: (kind, text) => `<div class="notice ${kind}">${esc(text)}</div>`,
    findMod: () => ({id: 'jellyfin', name: 'Jellyfin', installed: true, ...app}),
    api: async (route, opts = {}) => { calls.push({route, opts}); return storage; },
    formDialog: opts => { dlg = opts; },
    toast: () => {},
    refresh: () => {},
  });
  vm.runInContext(`const ACT = {${slice('  async modStorage(b) {', '  dismissSetupNotice:')}}; this.ACT = ACT;`, ctx);
  await ctx.ACT.modStorage({dataset: {id: 'jellyfin'}});
  return {calls, dlg};
}

const libStorage = over => ({label: 'Media library', library: true, current: null, currentIndex: -1, sharedWith: [], sync: null, sharedRun: null, failover: false, cluster: null,
  volumes: [{index: 0, label: 'Internal storage', free: 8.3e9, needsAccess: false}], ...over});

test('the Shared data category appears only for a module another phone owns', async () => {
  // Shared-in: the category, the owner-named option and its explanation all render.
  const shared = await openStorage(libStorage({cluster: {owner: DEN, ownerName: 'Den phone', exists: true, size: 123}}));
  assert.match(shared.dlg.body, /vol-cat">Shared data</);
  assert.match(shared.dlg.body, /value="shared"/);
  assert.match(shared.dlg.body, /Shared data from Den phone/);
  assert.match(shared.dlg.body, /Runs here when Den phone is off or not running the app/);
  assert.match(shared.dlg.body, /The app uses the other phone.*copy of the data; this phone.*own copy stays untouched\./);
  assert.equal(shared.dlg.title, 'Media library location');
  // Not checked until the option is on.
  assert.doesNotMatch(shared.dlg.body, /value="shared" checked/);

  // The option remembers its state: sharedRun set → checked.
  const on = await openStorage(libStorage({cluster: {owner: DEN, ownerName: 'Den phone', exists: false, size: 0}, sharedRun: DEN}));
  assert.match(on.dlg.body, /value="shared" checked/);

  // Available offline on from the Shared data page (source set, failover option not): the shared
  // option is checked too — that is the dataset the module currently uses.
  const standby = await openStorage(libStorage({cluster: {owner: DEN, ownerName: 'Den phone', exists: true, size: 5}, sync: {role: 'replica', owner: 'Den phone', ownerId: DEN, source: DEN}}));
  assert.match(standby.dlg.body, /value="shared" checked/);

  // A standalone module: no category, no shared option, no shared notice.
  const alone = await openStorage(libStorage());
  assert.doesNotMatch(alone.dlg.body, /value="shared"/);
  assert.doesNotMatch(alone.dlg.body, /Shared data from/);
  assert.doesNotMatch(alone.dlg.body, /The app uses the other phone/);
  assert.match(alone.dlg.body, /Inside the app/);
});

test('a module with no library gets the data dialog with only the Shared data category', async () => {
  const s = await openStorage(libStorage({library: false, label: 'Library', cluster: {owner: DEN, ownerName: 'Den phone', exists: true, size: 9}}), {name: 'Bytestash'});
  assert.equal(s.dlg.title, 'Bytestash data');
  assert.doesNotMatch(s.dlg.body, /Inside the app/); // nothing local to move
  assert.doesNotMatch(s.dlg.body, /Existing files are not moved/); // the library notice is library-only
  assert.match(s.dlg.body, /value="shared"/);
});

test('submitting the dialog posts the shared option or the library move', async () => {
  const storage = libStorage({cluster: {owner: DEN, ownerName: 'Den phone', exists: true, size: 123}});
  const post = a => a.calls.find(c => c.opts.method === 'POST');
  const a = await openStorage(storage);
  await a.dlg.submit({elements: {volume: {value: 'shared'}}});
  assert.deepEqual(JSON.parse(JSON.stringify(post(a).opts.body)), {shared: DEN});
  assert.equal(post(a).opts.method, 'POST');

  // Any library location turns the option off and posts the volume as before.
  const b = await openStorage(storage);
  await b.dlg.submit({elements: {volume: {value: '0'}}});
  assert.deepEqual(JSON.parse(JSON.stringify(post(b).opts.body)), {volume: 0});
  const c = await openStorage(storage);
  await c.dlg.submit({elements: {volume: {value: '-1'}}});
  assert.deepEqual(JSON.parse(JSON.stringify(post(c).opts.body)), {volume: -1});
});

// ---- the module card's Change button ----------------------------------------------------------------

/** Renders the module card's data-location row (the real IIFE from modCard) for one module. */
function card(x) {
  const start = html.indexOf('const sharedIn = x.installed');
  assert.ok(start > 0, 'the data-location row exists in modCard');
  const bodyStart = html.lastIndexOf('${(() => {', start) + '${'.length;
  const bodyEnd = html.indexOf('})()}', start) + '})()}'.length - '}'.length;
  const expr = html.slice(bodyStart, bodyEnd);
  const ctx = vm.createContext({esc, icon: n => `<i-${n}/>`, node: SELF});
  vm.runInContext(`const x = ${JSON.stringify(x)}; this.out = ${expr};`, ctx);
  return ctx.out;
}

const baseCard = over => ({id: 'jellyfin', name: 'Jellyfin', installed: true, enabled: true, state: 'running', ...over});

test('the Change button also serves shared-in modules with no library of their own', () => {
  // A foreign-owned module without a library: the row names the shared copy and offers Change.
  const sharedIn = card(baseCard({storageLabel: null, sync: {role: 'remote', owner: 'Den phone', ownerId: DEN}}));
  assert.match(sharedIn, /data-act="modStorage"/);
  assert.match(sharedIn, /Shared copy from Den phone/);
  assert.match(sharedIn, />Shared data</); // the row labels the only data location

  // A library module keeps its row and button unchanged.
  const lib = card(baseCard({storageLabel: 'Media library', storageDir: null, sync: null}));
  assert.match(lib, /data-act="modStorage"/);
  assert.match(lib, /inside the app/);
  assert.doesNotMatch(lib, /Shared copy from/);

  // This phone owns the module (or is not in a cluster): no shared row, but the library row still
  // offers Change, and a plain module without a library offers nothing.
  const own = card(baseCard({storageLabel: null, sync: {role: 'owner', owner: undefined, ownerId: SELF}}));
  assert.doesNotMatch(own, /data-act="modStorage"/);
  const plain = card(baseCard({storageLabel: null, sync: null}));
  assert.doesNotMatch(plain, /data-act="modStorage"/);
  // A module this phone has not installed gets no Change button even when shared in.
  const notHere = card(baseCard({installed: false, storageLabel: null, sync: {role: 'remote', owner: 'Den phone', ownerId: DEN}}));
  assert.doesNotMatch(notHere, /data-act="modStorage"/);
});

// ---- the mock's storage semantics --------------------------------------------------------------------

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

test('the mock serves the shared option: select, remember, clear, and refuse wrong owners', async t => {
  const {request, state} = await fixture(t);
  state.self.syncViews = {jellyfin: {role: 'remote', owner: 'Den phone', ownerId: DEN}};
  const before = await request('modules/jellyfin/storage');
  assert.equal(before.status, 200);
  assert.equal(before.data.library, true);
  assert.equal(before.data.cluster.owner, DEN);
  assert.equal(before.data.sharedRun, null);
  assert.equal(before.data.failover, false);

  // Selecting the shared option points the dataset at the owner (Available offline on) and sticks;
  // it also enables the module here — the option means "run here when the owner is gone".
  const jelly = state.self.apps.find(a => a.def.id === 'jellyfin');
  jelly.enabled = false;
  assert.equal((await request('modules/jellyfin/storage', 'POST', {shared: DEN})).status, 200);
  assert.equal(jelly.enabled, true);
  const after = await request('modules/jellyfin/storage');
  assert.equal(after.data.sharedRun, DEN);
  assert.equal(state.self.sync.sources.jellyfin, DEN);

  // Moving the library turns the option off AND lifts the standby source: this phone runs on its
  // own data again, so the module is not left stopped.
  assert.equal((await request('modules/jellyfin/storage', 'POST', {volume: -1})).status, 200);
  assert.equal((await request('modules/jellyfin/storage')).data.sharedRun, null);
  assert.equal(state.self.sync.sources.jellyfin, '');

  // Turning it off directly, and refusing anyone but the real owner.
  await request('modules/jellyfin/storage', 'POST', {shared: DEN});
  assert.equal((await request('modules/jellyfin/storage', 'POST', {shared: ''})).status, 200);
  assert.equal((await request('modules/jellyfin/storage')).data.sharedRun, null);
  assert.equal((await request('modules/jellyfin/storage', 'POST', {shared: 'zzzz'})).status, 400);
});

test('the mock serves a shared-in module with no library and refuses the rest', async t => {
  const {request, state} = await fixture(t);
  // bytestash has no library folder of its own in the catalog: with a foreign owner it is a
  // valid dialog target (Shared data only); without one it has nothing to move.
  state.self.syncViews = {bytestash: {role: 'remote', owner: 'Den phone', ownerId: DEN}};
  const s = await request('modules/bytestash/storage');
  assert.equal(s.status, 200);
  assert.equal(s.data.library, false);
  assert.equal(s.data.cluster.owner, DEN);
  assert.equal((await request('modules/bytestash/storage', 'POST', {shared: DEN})).status, 200);
  assert.equal((await request('modules/bytestash/storage')).data.sharedRun, DEN);

  // A module nobody owns elsewhere and without a library: still no library to move.
  const none = await request('modules/mosquitto/storage');
  assert.equal(none.status, 400);
  assert.match(none.data.error ?? JSON.stringify(none.data), /no library to move/);
});

// ---- the copy in all four languages --------------------------------------------------------------------

test('the Shared data category copy is translated in every catalogue', () => {
  const section = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
  for (const row of ['Shared data from %1', 'Runs here when %1 is off or not running the app',
    'The app uses the other phone\'s copy of the data; this phone\'s own copy stays untouched.',
    '%1 data', 'Shared copy from %1']) {
    const line = section.split('\n').find(l => l.trim().startsWith(`['${row.replace(/'/g, "\\'")}'`));
    assert.ok(line, `row missing from DASH_ROWS: ${row}`);
    const cells = line.trim().match(/'((?:[^'\\]|\\.)*)'/g) ?? [];
    assert.ok(cells.length >= 4, `row needs four languages: ${row}`);
    for (const cell of cells.slice(1)) assert.notEqual(cell, "''", `empty translation: ${row}`);
  }
});