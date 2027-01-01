'use strict';
// The Service Manager's cluster awareness (who runs a module, and what this phone holds): the
// sync chip on module cards, the standby badge on fenced replicas, the Open Sync link, the copy
// in all four languages, and the mock's /api/modules simulation. The phone side
// (SyncCore.serviceRole / Sync.serviceSync) has its own JVM tests.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const {createMockServer} = require('./dashboard-mock/server.cjs');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8').replace(/\r\n/g, '\n');
const slice = (from, to) => html.slice(html.indexOf(from), html.indexOf(to));
const copySection = slice('// ---- Dashboard copy', '// ---- End dashboard copy');
const chipSection = slice('// ---- Service Manager: cluster awareness chips ----', '// ---- End cluster awareness chips ----');
const cardSection = slice('function modCard(x) {', '// Typical memory and CPU use');
const escIcon = html.slice(html.indexOf('const esc = s =>'), html.indexOf('\n', html.indexOf('const icon = name =>')));

function chipContext(locale) {
  const ctx = vm.createContext({navigator: {language: locale}, localStorage: {getItem: () => null}, MutationObserver: class { observe() {} takeRecords() { return []; } }, Intl,
    document: {documentElement: {lang: locale, dir: 'ltr'}, body: {nodeType: 1, matches: () => false, closest: () => null, getAttribute: () => null, childNodes: [], firstElementChild: null}, title: 'Homedroid'}});
  vm.runInContext(`${copySection}\n${escIcon}\n${chipSection}\n`, ctx);
  return ctx;
}

test('module cards carry the cluster chip for every sync role', () => {
  const chip = chipContext('en').syncChipHtml;
  // A standalone phone, or a module nobody owns, carries no chip at all.
  assert.equal(chip({}), '');
  assert.equal(chip({sync: {role: 'none'}}), '');
  assert.match(chip({sync: {role: 'owner'}}), /Sync owner/);
  assert.match(chip({sync: {role: 'replica', owner: 'phone-b'}}), /Standby: owned by phone-b/);
  assert.match(chip({sync: {role: 'remote', owner: 'phone-b'}}), /Runs on phone-b/);
  assert.match(chip({sync: {role: 'conflict'}}), /Sync conflict/);
  // The owner name comes from the cluster, not from us: it is escaped, never markup.
  assert.match(chip({sync: {role: 'replica', owner: '<b>'}}), /&lt;b&gt;/);
});

test('the chip copy is translated, not just present', () => {
  const chip = chipContext('pt-BR').syncChipHtml;
  assert.match(chip({sync: {role: 'replica', owner: 'phone-b'}}), /Em espera: propriedade de phone-b/);
  assert.match(chip({sync: {role: 'remote', owner: 'phone-b'}}), /Ativo em phone-b/);
  assert.match(chip({sync: {role: 'owner'}}), /Proprietário da sync/);
});

test('every phrase the Service Manager chips show has a row in all four languages', () => {
  const found = new Set(), add = s => found.add(s.replace(/\s+/g, ' ').trim());
  for (const m of `${chipSection}\n${cardSection}`.matchAll(/\bt\('((?:[^'\\]|\\.)*)'/g)) add(m[1].replace(/\\'/g, "'"));
  const ctx = vm.createContext({navigator: {language: 'en'}, localStorage: {getItem: () => null}, MutationObserver: class { observe() {} takeRecords() { return []; } }, Intl,
    document: {documentElement: {lang: 'en', dir: 'ltr'}, body: {nodeType: 1, matches: () => false, closest: () => null, getAttribute: () => null, childNodes: [], firstElementChild: null}, title: 'Homedroid'}});
  vm.runInContext(`${copySection}\nthis.rows = DASH_ROWS;`, ctx);
  const keys = new Set(ctx.rows.map(r => r[0]));
  for (const phrase of found) {
    assert.ok(keys.has(phrase), `missing catalogue row: ${phrase}`);
    assert.equal(ctx.rows.find(r => r[0] === phrase).length, 4, phrase);
  }
  assert.ok(found.has('Standby: owned by %1') && found.has('Runs on %1'), 'the chip phrases are covered');
});

test('the card markup wires the chip, the standby badge and the Shared data link', () => {
  assert.match(html, /const sy = syncChipHtml\(x\);/);
  // A fenced replica reads as standby, not as a broken or user-disabled module.
  assert.match(html, /x\.sync\?\.role === 'replica' \? `<span class="badge">\$\{esc\(t\('Standby'\)\)\}<\/span>`/);
  assert.match(html, /x\.sync \? `<a class="btn sm" href="#shared-data">\$\{icon\('sync'\)\}\$\{esc\(t\('Open Shared data'\)\)\}<\/a>`/);
  // The old Sync page is gone: no nav entry, no section, nothing links at #sync.
  assert.doesNotMatch(html, /data-tab="sync"/);
  assert.doesNotMatch(html, /href="#sync"/);
});

test('the mock reports the sync view on /api/modules only when the scenario sets it', async (t) => {
  const server = createMockServer({log() {}, delayMs: 1, jobStepMs: 1});
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${server.address().port}`;
  t.after(() => { server.closeAllConnections(); server.close(); });
  const modules = async () => {
    const res = await fetch(base + '/api/modules', {headers: {Authorization: 'Bearer demo'}});
    return (await res.json()).apps;
  };
  const pick = (apps, id) => apps.find(a => a.id === id);
  // A standalone phone reports nothing: no module carries a sync view.
  assert.equal(pick(await modules(), 'mosquitto').sync, undefined);
  server.state.self.syncViews = {
    mosquitto: {role: 'replica', owner: 'garage'},
    adguard: {role: 'remote', owner: 'garage'},
  };
  const apps = await modules();
  assert.deepEqual(pick(apps, 'mosquitto').sync, {role: 'replica', owner: 'garage'});
  assert.deepEqual(pick(apps, 'adguard').sync, {role: 'remote', owner: 'garage'});
  assert.equal(pick(apps, 'syncthing').sync, undefined);
});